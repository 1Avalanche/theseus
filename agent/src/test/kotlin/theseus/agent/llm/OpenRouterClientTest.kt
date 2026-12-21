package theseus.agent.llm

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import theseus.agent.expense.expenseDefinition
import theseus.agent.monitoring.DependencySignal
import theseus.agent.pipeline.ConversationMemory
import theseus.agent.pipeline.DialogReplies
import theseus.agent.pipeline.FakeDialogs
import theseus.agent.pipeline.TurnTools
import theseus.agent.pipeline.productionTools
import theseus.agent.texts.Texts
import java.time.Clock
import java.time.Duration

class OpenRouterClientTest {
    @Test
    fun `main request sends both domains with their full schemas and with summary`() =
        runTest {
            val captured = mutableListOf<String>()
            val client =
                client(
                    body = """{"model":"m","choices":[{"message":{"role":"assistant","content":"ok"}}]}""",
                    captured = captured,
                )
            val texts = Texts.load("texts/agent.properties")
            val dialogue = DialogReplies(texts).definition
            val reference = ConversationMemory(FakeDialogs(), texts).referenceTool
            for (summary in listOf(false, true)) {
                val messages =
                    listOf(ChatMessage(Role.SYSTEM, "Сири")) +
                        listOfNotNull(ChatMessage(Role.USER, "с".repeat(500)).takeIf { summary }) +
                        ChatMessage(Role.USER, "аня - 3000 еда")
                val definitions =
                    productionTools().map(TurnTools::compact) + dialogue + reference + expenseDefinition(allowCreate = summary)
                client.complete(LlmRequest(messages, definitions))
                val body = Json.parseToJsonElement(captured.last()).jsonObject
                assertEquals("2000", body.getValue("max_tokens").jsonPrimitive.content)
                assertEquals(
                    messages.map { it.content },
                    body.getValue("messages").jsonArray.map {
                        it.jsonObject
                            .getValue("content")
                            .jsonPrimitive.content
                    },
                )
                val functions =
                    body.getValue("tools").jsonArray.map {
                        assertEquals(
                            "function",
                            it.jsonObject
                                .getValue("type")
                                .jsonPrimitive.content,
                        )
                        it.jsonObject.getValue("function").jsonObject
                    }
                assertEquals(definitions.map { it.name }, functions.map { it.getValue("name").jsonPrimitive.content })
                assertEquals(definitions.map { it.parameters }, functions.map { it.getValue("parameters") })
                val expense = functions.first { it.getValue("name").jsonPrimitive.content == "expense_intent" }
                val action =
                    expense
                        .getValue("parameters")
                        .jsonObject
                        .getValue("properties")
                        .jsonObject
                        .getValue("action")
                        .jsonObject
                val actions = action.getValue("enum").jsonArray.map { it.jsonPrimitive.content }
                assertTrue(actions.containsAll(listOf("purchase", "repayment", "view", "archive", "delete_account")))
                assertEquals(summary, "create" in actions)
            }
        }

    @Test fun `provider failure reasons distinguish http malformed response and empty choices`() =
        runTest {
            for (status in listOf(
                HttpStatusCode.BadRequest,
                HttpStatusCode.Unauthorized,
                HttpStatusCode.TooManyRequests,
                HttpStatusCode.BadGateway,
            )) {
                val error = assertThrows<LlmException> { client(status, "private body").complete(request) }
                assertEquals(LlmFailure.HTTP, error.reason)
                assertEquals(status.value, error.httpStatus)
            }
            assertEquals(
                LlmFailure.INVALID_RESPONSE,
                assertThrows<LlmException> { client(body = "private malformed response").complete(request) }.reason,
            )
            assertEquals(
                LlmFailure.EMPTY_CHOICES,
                assertThrows<LlmException> { client(body = "{}").complete(request) }.reason,
            )
        }

    @Test fun `summary model output cap and effective window are enforced on wire`() =
        runTest {
            val sent = mutableListOf<String>()
            val http =
                HttpClient(
                    MockEngine { request ->
                        sent += (request.body as TextContent).text
                        respond(
                            """{"model":"summary/model","choices":[{"message":{"role":"assistant","content":"Сводка"}}]}""",
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    },
                ) { install(HttpTimeout) }
            val client =
                OpenRouterClient(
                    http,
                    "https://test",
                    "key",
                    models,
                    Duration.ofSeconds(30),
                    summaryModels = listOf("summary/model"),
                    contextTokens = 4000,
                )
            val result = client.complete(LlmRequest(listOf(ChatMessage(Role.USER, "История")), emptyList(), 1000, "summary"))
            assertEquals("summary", result.role)
            val wire = Json.parseToJsonElement(sent.single()).jsonObject
            assertEquals("summary/model", wire.getValue("model").jsonPrimitive.content)
            assertEquals("1000", wire.getValue("max_tokens").jsonPrimitive.content)
            assertThrows<LlmBudgetException> { client.complete(request.copy(messages = listOf(ChatMessage(Role.USER, "x".repeat(2500))))) }
            assertEquals(1, sent.size)
        }

    private val signal = DependencySignal(Clock.systemUTC())
    private val models = listOf("anthropic/claude-haiku-5.5", "google/gemini-3.1-flash-lite")

    private fun client(
        status: HttpStatusCode = HttpStatusCode.OK,
        body: String,
        captured: MutableList<String> = mutableListOf(),
        headers: MutableList<String?> = mutableListOf(),
    ): OpenRouterClient {
        val engine =
            MockEngine { request ->
                captured += (request.body as TextContent).text
                headers += request.headers[HttpHeaders.Authorization]
                respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        return OpenRouterClient(
            HttpClient(engine) { install(HttpTimeout) },
            "https://or.test/api/v1",
            "or-key",
            models,
            Duration.ofSeconds(30),
            signal,
        )
    }

    private val request =
        LlmRequest(
            messages = listOf(ChatMessage(Role.SYSTEM, "Ты Сири"), ChatMessage(Role.USER, "напомни через 5 минут")),
            tools = listOf(ToolDefinition("create_reminder", "Создать", JsonObject(emptyMap()))),
        )

    @Test
    fun `sends fallback models tools and data collection deny`() =
        runTest {
            val captured = mutableListOf<String>()
            val headers = mutableListOf<String?>()
            client(
                body = """{"model":"m","choices":[{"message":{"role":"assistant","content":"ok"}}]}""",
                captured = captured,
                headers = headers,
            ).complete(request)

            val sent = Json.parseToJsonElement(captured.single()).jsonObject
            assertEquals(models, sent["models"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("deny", sent["provider"]!!.jsonObject["data_collection"]!!.jsonPrimitive.content)
            assertEquals("2000", sent["max_tokens"]!!.jsonPrimitive.content)
            assertEquals(
                "create_reminder",
                sent["tools"]!!
                    .jsonArray[0]
                    .jsonObject["function"]!!
                    .jsonObject["name"]!!
                    .jsonPrimitive.content,
            )
            assertEquals(
                "system",
                sent["messages"]!!
                    .jsonArray[0]
                    .jsonObject["role"]!!
                    .jsonPrimitive.content,
            )
            assertEquals("Bearer or-key", headers.single())
        }

    @Test
    fun `parses tool calls model and usage`() =
        runTest {
            val body =
                """{"id":"gen-1","model":"google/gemini-3.1-flash-lite","choices":[{"message":{"role":"assistant","content":null,""" +
                    """"tool_calls":[{"id":"call_1","type":"function",""" +
                    """"function":{"name":"create_reminder","arguments":"{\"text\":\"X\"}"}}]}}],""" +
                    """"usage":{"prompt_tokens":2100,"completion_tokens":85,"cost":0.0002}}"""

            val response = client(body = body).complete(request)

            assertEquals("google/gemini-3.1-flash-lite", response.model)
            assertEquals(ToolCall("call_1", "create_reminder", """{"text":"X"}"""), response.message.toolCalls.single())
            assertEquals(LlmUsage(2100, 85, costUsd = "0.0002"), response.usage)
            assertEquals("gen-1", response.generationId)
        }

    @Test
    fun `outgoing tool definition includes required function type`() =
        runTest {
            val captured = mutableListOf<String>()
            client(
                body = """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}""",
                captured = captured,
            ).complete(request)

            val sent = Json.parseToJsonElement(captured.single()).jsonObject
            val tool = sent["tools"]!!.jsonArray.single().jsonObject
            assertEquals("function", tool["type"]?.jsonPrimitive?.content)
        }

    @Test
    fun `outgoing assistant tool call history includes required function type`() =
        runTest {
            val captured = mutableListOf<String>()
            val call = ChatMessage(Role.ASSISTANT, null, toolCalls = listOf(ToolCall("call_1", "create_reminder", "{}")))
            client(
                body = """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}""",
                captured = captured,
            ).complete(LlmRequest(listOf(call, ChatMessage(Role.TOOL, "{}", toolCallId = "call_1")), request.tools))

            val messages = Json.parseToJsonElement(captured.single()).jsonObject["messages"]!!.jsonArray
            val serializedCall =
                messages
                    .first()
                    .jsonObject["tool_calls"]!!
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals("function", serializedCall["type"]?.jsonPrimitive?.content)
            assertEquals("call_1", serializedCall["id"]!!.jsonPrimitive.content)
            assertEquals(
                "call_1",
                messages
                    .last()
                    .jsonObject["tool_call_id"]!!
                    .jsonPrimitive.content,
            )
        }

    @Test
    fun `http error becomes llm exception`() =
        runTest {
            assertThrows<LlmException> { client(HttpStatusCode.BadGateway, "{}").complete(request) }
            assertEquals("502", signal.snapshot()["last_code"]!!.jsonPrimitive.content)
            assertEquals("1", signal.snapshot()["consecutive_errors"]!!.jsonPrimitive.content)
        }

    @Test
    fun `successful response clears failure without erasing counters`() =
        runTest {
            assertThrows<LlmException> { client(HttpStatusCode.Unauthorized, "private body").complete(request) }
            client(body = """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}""").complete(request)
            assertEquals("null", signal.snapshot()["failing_since"].toString())
            assertEquals(
                "1",
                signal
                    .snapshot()["errors"]!!
                    .jsonObject["401"]!!
                    .jsonPrimitive.content,
            )
        }

    @Test
    fun `tool result message is serialized with tool call id`() {
        val wire =
            client(body = "{}").toWire(
                LlmRequest(listOf(ChatMessage(Role.TOOL, "{\"status\":\"created\"}", toolCallId = "call_1")), emptyList()),
            )

        assertEquals("tool", wire.messages.single().role)
        assertEquals("call_1", wire.messages.single().toolCallId)
        assertEquals(null, wire.tools)
    }
}
