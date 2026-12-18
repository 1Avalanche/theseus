package theseus.agent.pipeline

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import theseus.agent.llm.ToolCall

class ReminderRequestsTest {
    @Test
    fun `relative date alias needs the same day in the current request`() {
        val call = ToolCall("move", "update_reminder", """{"reminder_id":4,"when":{"date":"tomorrow"}}""")
        val normalized = ReminderRequests.normalizeRelativeDate(call, "Перенеси на завтра утром")
        assertEquals(
            Json.parseToJsonElement("""{"reminder_id":4,"when":{"after":{"days":1},"part_of_day":"morning"}}"""),
            Json.parseToJsonElement(normalized.argumentsJson),
        )
        assertEquals(call, ReminderRequests.normalizeRelativeDate(call, "Перенеси на послезавтра"))
        assertEquals(call, ReminderRequests.normalizeRelativeDate(call, "Перенеси, но не завтра утром"))
        val invalid = call.copy(argumentsJson = """{"reminder_id":4,"when":{"date":"2026-02-31"}}""")
        assertEquals(invalid, ReminderRequests.normalizeRelativeDate(invalid, "Перенеси на 31 февраля"))
    }

    @Test
    fun `shortcut handles a single clear request without claiming compound requests`() {
        assertNull(ReminderRequests.create("Напомни купить хлеб и забрать посылку завтра утром"))
        assertNull(ReminderRequests.create("Напомни полить цветы каждый день начиная с завтра"))
        assertNull(ReminderRequests.create("Напомни об этом завтра"))
        assertNull(ReminderRequests.create("Завтра утром не существует?"))
        assertNull(ReminderRequests.deleteScope("Удали все напоминания"))
        val call = requireNotNull(ReminderRequests.create("Напомни сходить в Озон послезавтра утром"))
        assertEquals(
            Json.parseToJsonElement("""{"after":{"days":2},"part_of_day":"morning"}"""),
            Json.parseToJsonElement(call.argumentsJson).jsonObject["when"],
        )
    }
}
