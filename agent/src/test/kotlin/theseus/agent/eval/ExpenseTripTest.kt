package theseus.agent.eval

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestFactory
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.LlmClient
import theseus.agent.llm.LlmRequest
import theseus.agent.llm.LlmResponse
import theseus.agent.llm.Role
import theseus.agent.pipeline.MessageHandlerTest.FakeLlm
import java.nio.file.Path

@Tag("expense-trips")
class ExpenseTripTest {
    @TestFactory
    fun `trips through system callbacks and core`() =
        tripCases.map { case ->
            val name = case.string("trip")
            DynamicTest.dynamicTest(name) {
                val script = TripScripts.answers(name)
                val client = FakeLlm(*script.toTypedArray())
                val data = EvalData(Path.of("..").toAbsolutePath().normalize())
                val offline =
                    object : LlmClient {
                        override suspend fun complete(request: LlmRequest): LlmResponse =
                            if (request.role == "summary") {
                                LlmResponse(ChatMessage(Role.ASSISTANT, "Обсуждали поездку."), "test/summary", null)
                            } else {
                                client.complete(request)
                            }
                    }
                val result = runBlocking { runTrip(EvalHarness(data, case), offline) }
                assertEquals("true", result.assessment["automatic_pass"].toString(), result.transcript)
                assertEquals(script.size, client.requests.size, result.transcript)
                if (name == "Сочи") {
                    val history = client.requests[4].messages.filter { it.role == Role.ASSISTANT }
                    assertTrue(history.any { "150000" in it.content.orEmpty() && "пляж" in it.content.orEmpty() })
                }
                if (name == "Питер") {
                    val breakfast = client.requests[3]
                    val context =
                        breakfast.messages
                            .last()
                            .content
                            .orEmpty()
                    assertTrue("купить билеты обратно" in context && "Питер" in context && "Казань" in context, context)
                    assertTrue(breakfast.tools.map { it.name }.containsAll(listOf("expense_intent", "create_reminder")))
                }
            }
        }
}
