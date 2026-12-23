package theseus.agent.pipeline

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theseus.agent.texts.Texts

class DialogRepliesTest {
    @Test
    fun `specific clarification topics explain actual problem without claiming changes`() {
        for ((topic, key) in mapOf(
            "unsupported_recurrence" to "reply.unsupported_recurrence",
            "invalid_date" to "reply.error.invalid_date",
            "choose_reminder" to "reply.choose_reminder",
            "missing_time" to "reply.missing_time",
            "missing_text" to "reply.missing_text",
            "invalid_time" to "reply.error.invalid_time",
            "time_in_past" to "reply.error.time_in_past",
            "unclassified" to "reply.unclassified",
        )) {
            val result = replies.execute(Json.parseToJsonElement("""{"topic":"$topic"}""").jsonObject)
            assertFalse(result.isError)
            assertEquals(texts.get(key), result.text)
            assertFalse(result.text.contains("Календарь"))
        }
    }

    @Test
    fun `timezone topic needs trusted active profile and rejects model supplied timezone`() {
        val user = theseus.agent.core.CoreUser(7, 7, "active", "Анна", "female", "Asia/Yekaterinburg")
        val arguments = Json.parseToJsonElement("""{"topic":"current_timezone"}""").jsonObject
        assertEquals("В настройках твой часовой пояс — Asia/Yekaterinburg.", replies.execute(arguments, user).text)
        assertTrue(replies.execute(arguments).isError)
        assertTrue(replies.execute(arguments, user.copy(status = "revoked")).isError)
        assertTrue(replies.execute(arguments, user.copy(timezone = null)).isError)
        for (injected in listOf(
            """{"topic":"current_timezone","timezone":"Europe/Berlin"}""",
            """{"topic":"current_timezone","user_id":42}""",
        )) {
            assertTrue(replies.execute(Json.parseToJsonElement(injected).jsonObject, user).isError)
        }
    }

    private val texts = Texts.load("texts/agent.properties")
    private val replies = DialogReplies(texts)

    @Test
    fun `start is repeatable and independent of bot username or start payload`() {
        val expected = texts.get("reply.greeting")
        for (command in listOf("/start", "/start", "/start@theseus_test", "/start@theseus_prod", "/start payload")) {
            assertEquals(expected, replies.commandReply(command))
        }
        assertNull(replies.commandReply("/starter"))
        assertNull(replies.commandReply("кто ты"))
    }

    @Test
    fun `capabilities and help show reminders and bills without timezone instructions`() {
        val result = replies.execute(Json.parseToJsonElement("""{"topic":"capabilities"}""").jsonObject)

        assertFalse(result.isError)
        assertEquals(listOf("Напоминания", "Счета"), result.text.split("\n\n").map { it.lineSequence().first() })
        assertTrue(result.text.contains("/expenses"))
        assertFalse(result.text.contains("часовой пояс", ignoreCase = true))
        assertFalse(result.text.contains("/timezone"))
        assertEquals(result.text, replies.commandReply("/help"))
        assertEquals(result.text, replies.commandReply("/help@theseus_prod"))
    }

    @Test
    fun `greeting never repeats onboarding presentation`() {
        val result = replies.execute(Json.parseToJsonElement("""{"topic":"greeting"}""").jsonObject)
        assertEquals("Привет. Что нужно сделать?", result.text)
        assertFalse(result.text.contains(texts.get("reply.welcome")))
    }

    @Test
    fun `introduction has fixed identity one approved variant and current capabilities`() {
        for (index in 0 until 6) {
            val reply = DialogReplies(texts) { index }.execute(Json.parseToJsonElement("""{"topic":"introduction"}""").jsonObject)
            assertEquals(
                listOf(texts.get("reply.about"), texts.get("reply.about.variant.${index + 1}"), texts.get("reply.capabilities"))
                    .joinToString("\n\n"),
                reply.text,
            )
        }
    }

    @Test
    fun `model selects approved topic without supplying user facing text`() {
        val result = replies.execute(Json.parseToJsonElement("""{"topic":"about"}""").jsonObject)

        assertFalse(result.isError)
        assertEquals(texts.get("reply.about"), result.text)
        assertTrue(result.text.contains("ИИ-ассистент"))
    }

    @Test
    fun `model cannot override template profile or confirm imaginary changes`() {
        val invalid =
            listOf(
                "{}",
                """{"topic":"created"}""",
                """{"topic":true}""",
                """{"topic":null}""",
                """{"topic":"about","text":"Календарь создан"}""",
                """{"topic":"greeting","name":"Чужое имя"}""",
            )
        for (arguments in invalid) {
            val result = replies.execute(Json.parseToJsonElement(arguments).jsonObject)
            assertTrue(result.isError, arguments)
            assertEquals(texts.get("tool.invalid_dialogue"), result.text)
        }
    }

    @Test
    fun `clarification asks for missing part without discarding dialogue context`() {
        val result = replies.execute(Json.parseToJsonElement("""{"topic":"clarify"}""").jsonObject)

        assertFalse(result.isError)
        assertEquals(texts.get("reply.clarify"), result.text)
        assertTrue(result.text.contains("недостающую часть"))
    }
}
