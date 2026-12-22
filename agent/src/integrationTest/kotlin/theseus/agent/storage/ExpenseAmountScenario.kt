package theseus.agent.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import theseus.agent.core.CoreClient
import theseus.agent.core.CoreUser
import theseus.agent.core.ToolSpec
import theseus.agent.expense.ExpenseFlow
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.LlmClient
import theseus.agent.llm.LlmRequest
import theseus.agent.llm.LlmResponse
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall
import theseus.agent.pipeline.MessageHandler
import theseus.agent.pipeline.ReplyRenderer
import theseus.agent.prompt.PromptBuilder
import theseus.agent.system.EventSnapshot
import theseus.agent.system.Incoming
import theseus.agent.system.RestReply
import theseus.agent.system.SystemCore
import theseus.agent.system.finishWithParts
import theseus.agent.texts.Texts
import java.time.Clock
import java.util.UUID

internal class ExpenseAmountScenario(
    private val clock: Clock,
) {
    private val texts = Texts.load("texts/agent.properties")
    private val user = CoreUser(980, 9980, "active", "Настя", "female", "UTC")
    private val account = """{"id":21,"name":"Отпуск","timezone":"UTC","version":2,"owner_participant":10}"""
    private val snapshot = """{"account":$account,"people":[{"id":10,"name":"Настя","active":true},
        {"id":11,"name":"Паша","active":true},{"id":12,"name":"Оля","active":true},{"id":13,"name":"Олег","active":true}]}"""
    private var calls = 0
    private var preview: JsonObject? = null
    private val endpoint =
        SystemCore { _, _, body, operation ->
            check(operation == null)
            val request = requireNotNull(body)
            val raw =
                when (request.getValue("action").jsonPrimitive.content) {
                    "dialog_context" -> """{"accounts":[{"name":"Отпуск","people":["Настя","Паша","Оля","Олег"],"owner":"Настя"}]}"""
                    "accounts" -> """{"accounts":[$account]}"""
                    "snapshot" -> snapshot
                    "purchase" -> {
                        preview = request
                        """{"snapshot":$snapshot,"after":[{"kind":"purchase","date":"2026-12-21","description":"пиво","payer":11,"total":75000,
                    "shares":[{"person":10,"kopecks":25000},{"person":11,"kopecks":25000},{"person":12,"kopecks":25000}]}]}"""
                    }
                    else -> error("Неожиданный вызов")
                }
            RestReply(200, Json.parseToJsonElement(raw).jsonObject)
        }
    private val core =
        object : CoreClient {
            override suspend fun findUserByChat(chatId: Long) = user

            override suspend fun listTools() = emptyList<ToolSpec>()

            override suspend fun callTool(
                userId: Long,
                name: String,
                arguments: JsonObject,
            ) = error("Не нужен MCP")

            override suspend fun callTool(
                userId: Long,
                name: String,
                arguments: JsonObject,
                operationId: UUID,
                confirmation: JsonObject?,
            ) = error("Не нужен MCP")
        }
    private val llm =
        object : LlmClient {
            override suspend fun complete(request: LlmRequest): LlmResponse {
                check(++calls == 1)
                val args = """{"action":"purchase","purchases":[{"description":"пиво","payer":"Паша","people":["я","Паша","Оля"]}]}"""
                return LlmResponse(ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("p", "expense_intent", args))), "fake", null)
            }
        }

    private fun handler(store: JdbcAgentStore) =
        MessageHandler(
            core,
            llm,
            PromptBuilder.fromResources(texts),
            ReplyRenderer(texts),
            texts,
            clock,
            dialogs = store.dialogs,
            expenses = ExpenseFlow(endpoint, store, clock),
            store = store,
        )

    suspend fun start(store: JdbcAgentStore) {
        val text = "отпуск - Паша платил за пиво (только я, он и Оля)"
        val event = "missing-amount-980"
        store.beginEvent(EventSnapshot(Incoming(event, user.chatId, text), user, null))
        val reply = requireNotNull(handler(store).handleReply(user.chatId, text, event))
        assertEquals("Сколько за «пиво»?", reply.text)
        assertEquals(null, preview)
        store.finishWithParts(event, reply)
        store.delivered(event)
    }

    suspend fun resume(store: JdbcAgentStore) {
        val reply = requireNotNull(handler(store).handleReply(user.chatId, "750", "amount-980"))
        assertTrue(reply.buttons.isNotEmpty(), reply.text)
        val request = requireNotNull(preview)
        assertEquals("21", request["account"].toString())
        val row =
            request
                .getValue("purchases")
                .jsonArray
                .single()
                .jsonObject
        assertEquals("[10,11,12]", row["people"].toString())
        assertEquals("11", row["payer"].toString())
        assertEquals("75000", row["kopecks"].toString())
        assertEquals(1, calls)
    }
}
