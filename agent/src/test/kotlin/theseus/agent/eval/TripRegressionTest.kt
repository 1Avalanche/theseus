package theseus.agent.eval

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestFactory
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall
import theseus.agent.pipeline.MessageHandlerTest.FakeLlm
import java.nio.file.Path

@Tag("expense-trips")
class TripRegressionTest {
    private val saved = objectJson(requireNotNull(javaClass.getResource("/expense-live-regressions.json")).readText())

    @TestFactory
    fun `recent live failures replay through application and database`() =
        listOf("expense-live-latest", "expense-live-final-review", "expense-live-replies")
            .flatMap { name ->
                objectJson(requireNotNull(javaClass.getResource("/$name.json")).readText()).rows("cases")
            }.map { item ->
                val row = item.jsonObject
                DynamicTest.dynamicTest("${row.string("model")} · ${row.string("input")}") {
                    val case = stagedTrips.single { it.string("id") == row.string("case_id") }
                    val replies =
                        listOfNotNull(row.getValue("answer").jsonObject, row["retry"]?.jsonObject).map { answer ->
                            ChatMessage(Role.ASSISTANT, answer["content"]?.jsonPrimitive?.contentOrNull, calls(answer, "calls"))
                        }
                    val client = FakeLlm(*replies.toTypedArray())
                    val data = EvalData(Path.of("..").toAbsolutePath().normalize())
                    val result = runBlocking { runTrip(EvalHarness(data, case), client) }
                    assertEquals("true", result.assessment["automatic_pass"].toString(), result.transcript)
                    assertEquals(replies.size, client.requests.size)
                    if (row.string("input") == "перенеси на 12") {
                        val prompt =
                            client.requests
                                .last()
                                .messages
                                .last()
                                .content
                                .orEmpty()
                        assertTrue("без scope и occurrence_local" in prompt, prompt)
                        assertTrue("\"next_occurrence_local\"" !in prompt, prompt)
                    }
                    row["retry_hint"]?.jsonPrimitive?.content?.let { hint ->
                        assertTrue(
                            client.requests
                                .last()
                                .messages
                                .last()
                                .content
                                .orEmpty()
                                .contains(hint),
                            hint,
                        )
                    }
                }
            }

    @TestFactory
    fun `latest recorded replies are recovered before saving`() =
        objectJson(requireNotNull(javaClass.getResource("/expense-live-followup.json")).readText()).map { (id, value) ->
            val row = value.jsonObject
            DynamicTest.dynamicTest("${row.string("model")} · ${row.string("input")}") {
                val case = stagedTrips.single { it.string("id") == id }
                val answer = ChatMessage(Role.ASSISTANT, row["content"]?.jsonPrimitive?.contentOrNull, calls(row, "calls"))
                val retry = calls(row, "retry_calls").takeIf { it.isNotEmpty() }?.let { ChatMessage(Role.ASSISTANT, null, it) }
                val client = FakeLlm(*listOfNotNull(answer, retry).toTypedArray())
                val data = EvalData(Path.of("..").toAbsolutePath().normalize())
                val result = runBlocking { runTrip(EvalHarness(data, case), client) }
                assertEquals("true", result.assessment["automatic_pass"].toString(), result.transcript)
                assertEquals(if (retry == null) 1 else 2, client.requests.size)
                if (retry != null) {
                    val content =
                        client.requests
                            .last()
                            .messages
                            .last()
                            .content
                            .orEmpty()
                    assertTrue(content.contains("\"mentioned_account\":\"Казань\""), content)
                    assertTrue(content.contains("вызови expense_intent"), content)
                }
            }
        }

    private fun calls(
        row: kotlinx.serialization.json.JsonObject,
        key: String,
    ) = row.rows(key).mapIndexed { index, item ->
        ToolCall("saved-$index", item.jsonObject.string("tool"), item.jsonObject.string("arguments"))
    }

    @TestFactory
    fun `recorded model replies are checked before saving`() =
        saved.map { (id, value) ->
            val row = value.jsonObject
            DynamicTest.dynamicTest(row.string("input")) {
                val case = stagedTrips.single { it.string("id") == id }
                val calls =
                    row.rows("calls").map { item ->
                        ToolCall("saved", item.jsonObject.string("tool"), item.jsonObject.string("arguments"))
                    }
                val answer = ChatMessage(Role.ASSISTANT, row["content"]?.jsonPrimitive?.contentOrNull, calls)
                val retry =
                    when (id) {
                        "expense-trip-1-step-2" -> TripScripts.answers("Командировка")[1]
                        "expense-trip-3-step-4" -> {
                            val edits = TripScripts.answers("Сочи")[4]
                            edits.copy(toolCalls = listOf(edits.toolCalls.last()))
                        }
                        "expense-trip-4-step-4" -> TripScripts.answers("Казань")[3]
                        else -> null
                    }
                val client = FakeLlm(*listOfNotNull(answer, retry).toTypedArray())
                val data = EvalData(Path.of("..").toAbsolutePath().normalize())
                val result = runBlocking { runTrip(EvalHarness(data, case), client) }
                assertEquals("true", result.assessment["automatic_pass"].toString(), result.transcript)
                assertEquals(if (retry == null) 1 else 2, client.requests.size)
                val original =
                    client.requests
                        .first()
                        .messages
                        .last()
                        .content
                        .orEmpty()
                assertTrue(original.endsWith(row.string("input")), original)
                if (retry != null) {
                    val second =
                        client.requests
                            .last()
                            .messages
                            .last()
                            .content
                            .orEmpty()
                    assertTrue(second.contains(if (calls.isEmpty()) "вызови expense_intent" else "Проверь доли"), second)
                }
            }
        }
}
