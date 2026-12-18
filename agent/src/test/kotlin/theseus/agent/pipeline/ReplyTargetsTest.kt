package theseus.agent.pipeline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theseus.agent.llm.ToolCall

class ReplyTargetsTest {
    @Test fun `weekdays and clock times are not list numbers`() {
        for (text in listOf("Вторник утром", "пятница", "2.30", "2:30", "2.12")) assertNull(quotedNumber(text))
        assertEquals(2L, quotedNumber("Перенеси второй на завтра"))
        assertEquals(3L, quotedNumber("Третью, пожалуйста"))
        assertEquals(4L, quotedNumber("Пункт 4, перенеси"))
    }

    @Test fun `single occurrence must not change entire series even without occurrence metadata`() {
        val reference = ReplyReference(17, "", title = "Забрать посылку", recurring = true)
        val call = ToolCall("move", "update_reminder", """{"reminder_id":17,"scope":"series","when":{"time":"11:00"}}""")
        assertFalse(reference.allows(call, "Перенеси только на завтра"))
        assertFalse(reference.allows(call, "Перенеси пачки трейсов на завтра"))
        assertTrue(reference.allows(call, "Перенеси второй на 11"))
        assertTrue(reference.allows(call, "Перенеси посылку на 11"))
        assertTrue(reference.allows(call, "Перенеси всю серию на 11"))
    }
}
