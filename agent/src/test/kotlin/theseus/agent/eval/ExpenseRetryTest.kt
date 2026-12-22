package theseus.agent.eval

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall
import theseus.agent.pipeline.MessageHandlerTest.FakeLlm
import java.nio.file.Path

class ExpenseRetryTest {
    private val data = EvalData(Path.of("..").toAbsolutePath().normalize())

    private fun harness(text: String) = EvalHarness(data, JsonObject(tripCases.first() + ("input" to JsonPrimitive(text))))

    @Test
    fun `a repeated ungrounded split asks about recipients without mutation`() =
        runTest {
            val args = """{"action":"purchase","purchases":[{"payer":"Настя","people":["Настя"],"amount":"600","description":"вода"}]}"""
            val wrong = ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("1", "expense_intent", args)))
            val llm = FakeLlm(wrong, wrong)
            val test = harness("еще я (Настя) 600 за воду")
            val reply = requireNotNull(test.run(llm))
            assertEquals(2, llm.requests.size)
            assertTrue(reply.text.contains("На кого разделить"), reply.text)
            assertTrue(reply.buttons.isEmpty())
            assertTrue(test.executed.isEmpty())
        }

    @Test
    fun `a reminder request with free text does not retry as an expense`() =
        runTest {
            val llm = FakeLlm(ChatMessage(Role.ASSISTANT, "Напоминание готово"))
            val test = harness("напомни завтра в 10 купить воду")
            test.run(llm)
            assertEquals(1, llm.requests.size)
            assertTrue(test.executed.isEmpty())
        }
}
