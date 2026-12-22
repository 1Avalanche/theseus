package theseus.agent.pipeline

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import theseus.agent.llm.ToolCall
import theseus.agent.system.value

class ReplyMoveSourceTest {
    private val source = "2026-12-22T10:00"
    private val reply = ReplyReference(1, "", activeOneTimeAt = source)
    private val move =
        ToolCall("move", "update_reminder", """{"reminder_id":1,"scope":"occurrence","when":{"time":"12:00"}}""")

    @Test
    fun `a bound active one time move gets its original time from core`() {
        val fixed = reply.withOneTimeMoveSource(move)
        val args = Json.parseToJsonElement(fixed.argumentsJson).jsonObject
        assertEquals(source, args.value("occurrence_local"))
        assertEquals("occurrence", args.value("scope"))
    }

    @Test
    fun `series other actions and explicit original time are left alone`() {
        assertEquals(move, reply.copy(recurring = true, activeOneTimeAt = null).withOneTimeMoveSource(move))
        val explicit =
            move.copy(
                argumentsJson = move.argumentsJson.replace("\"scope\"", "\"occurrence_local\":\"2026-12-22T08:00\",\"scope\""),
            )
        val otherTarget = move.copy(argumentsJson = move.argumentsJson.replace("\"reminder_id\":1", "\"reminder_id\":2"))
        val snooze = move.copy(name = "snooze_reminder")
        val delete = move.copy(name = "delete_reminder")
        for (call in listOf(explicit, otherTarget, snooze, delete)) {
            assertEquals(call, reply.withOneTimeMoveSource(call))
        }
    }
}
