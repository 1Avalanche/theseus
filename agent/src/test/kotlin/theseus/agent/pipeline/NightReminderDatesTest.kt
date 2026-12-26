package theseus.agent.pipeline

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theseus.agent.core.CoreUser
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall
import theseus.agent.pipeline.MessageHandlerTest.FakeCore
import theseus.agent.pipeline.MessageHandlerTest.FakeLlm
import theseus.agent.prompt.PromptBuilder
import theseus.agent.system.BotReply
import theseus.agent.system.EventSnapshot
import theseus.agent.system.InMemoryAgentStore
import theseus.agent.system.Incoming
import theseus.agent.system.ReminderReplyLinks
import theseus.agent.system.finishWithParts
import theseus.agent.texts.Texts
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class NightReminderDatesTest {
    private val texts = Texts.load("texts/agent.properties")
    private val user = CoreUser(7, 42, "active", "Аня", "female", "Asia/Yekaterinburg")
    private val night = Instant.parse("2026-11-30T19:20:00Z")

    @Test
    fun `night shortcut asks for dates and accepts a short answer after restart`() =
        runTest {
            for ((answer, date, replyTo) in listOf(Triple("1", "2026-12-01", null), Triple("2 декабря", "2026-12-02", 77L))) {
                val turn = Conversation(night)
                val question = turn.send("Напомни купить хлеб завтра утром", bind = true)
                assertEquals("На какое число поставить — 1 декабря (вторник) или 2 декабря (среда)? Напиши число.", question.text)
                assertTrue(turn.core.calls.isEmpty())
                turn.restart(night.plusSeconds(60))
                turn.send(answer, replyTo)
                val (_, tool, arguments) = turn.core.calls.single()
                assertEquals("create_reminder", tool)
                assertEquals(
                    Json.parseToJsonElement("""{"text":"Купить хлеб","when":{"date":"$date","part_of_day":"morning"}}"""),
                    arguments,
                )
                assertTrue(turn.llm.requests.isEmpty())
            }
        }

    @Test
    fun `model date from tomorrow wording is held until the number is confirmed`() =
        runTest {
            val turn = Conversation(night, create("""{"date":"2026-12-02","time":"11:00"}"""))
            val question = turn.send("напомни завтра в 11 купить хлеб")
            assertTrue(question.text.contains("1 декабря (вторник) или 2 декабря (среда)"))
            assertTrue(turn.core.calls.isEmpty())
            assertEquals(question.text, turn.send("завтра").text)
            turn.send("1-го")
            assertEquals(1, turn.llm.requests.size)
            val (_, _, arguments) = turn.core.calls.single()
            assertEquals(
                Json.parseToJsonElement("""{"date":"2026-12-01","time":"11:00"}"""),
                arguments["when"],
            )
        }

    @Test
    fun `a dotted clock time does not count as a calendar date`() =
        runTest {
            val turn = Conversation(night, create("""{"time":"09:05"}"""))
            assertTrue(turn.send("Напомни купить хлеб в 9.05").text.contains("1 декабря (вторник)"))
            assertTrue(turn.core.calls.isEmpty())
        }

    @Test
    fun `a reminder draft without time lets core use its default after date selection`() =
        runTest {
            val turn = Conversation(night, create("{}"))
            assertTrue(turn.send("Напомни купить хлеб").text.contains("1 декабря (вторник)"))
            val request = turn.llm.requests.single()
            val systemMessage = request.messages.first()
            assertTrue(systemMessage.content.orEmpty().contains(texts.get("context.reminder_date")))
            assertTrue(turn.core.calls.isEmpty())
            turn.send("01.12")
            val (_, _, arguments) = turn.core.calls.single()
            assertEquals(Json.parseToJsonElement("""{"date":"2026-12-01"}"""), arguments["when"])
        }

    @Test
    fun `night is measured in user timezone at message time including both boundary minutes`() =
        runTest {
            for ((sourceTime, shouldAsk) in listOf(
                "2026-11-30T18:59:59Z" to false,
                "2026-11-30T19:00:00Z" to true,
                "2026-12-01T00:30:59Z" to true,
                "2026-12-01T00:31:00Z" to false,
            )) {
                val turn = Conversation(Instant.parse("2026-12-01T00:35:00Z"))
                val reply = turn.send("Напомни купить хлеб завтра утром", sourceTime = Instant.parse(sourceTime))
                assertEquals(shouldAsk, reply.parts.isNotEmpty(), sourceTime)
                assertEquals(shouldAsk, turn.core.calls.isEmpty(), sourceTime)
            }
        }

    @Test
    fun `night rule leaves dates weekdays intervals and recurring reminders in normal flow`() =
        runTest {
            val fixedTime = create("""{"date":"2026-12-04","time":"11:00"}""")
            for ((text, call) in listOf(
                "Напомни 4 декабря в 11 купить хлеб" to fixedTime,
                "Напомни 04.12 в 11 купить хлеб" to fixedTime,
                "Напомни в пятницу в 11 купить хлеб" to fixedTime,
                "Напомни через час купить хлеб" to create("""{"after":{"hours":1}}"""),
                "Напомни через неделю купить хлеб" to create("""{"after":{"days":7}}"""),
                "Напоминай купить хлеб каждую пятницу в 11" to
                    tool("""{"text":"Купить хлеб","recurrence":{"freq":"weekly","by_weekday":["FR"],"time":"11:00"}}"""),
            )) {
                val turn = Conversation(night, call)
                val reply = turn.send(text)
                assertTrue(reply.parts.isEmpty(), text)
                val (_, _, arguments) = turn.core.calls.single()
                assertEquals(
                    Json.parseToJsonElement(call.toolCalls.single().argumentsJson).jsonObject,
                    arguments,
                    text,
                )
            }
        }

    @Test
    fun `day after tomorrow offers the two corresponding dates across new year`() =
        runTest {
            val turn = Conversation(Instant.parse("2026-12-30T19:20:00Z"))
            val reply = turn.send("Напомни купить хлеб послезавтра утром")
            assertTrue(reply.text.contains("1 января (пятница) или 2 января (суббота)"), reply.text)
            assertTrue(turn.core.calls.isEmpty())
        }

    @Test
    fun `expired cancelled and superseded dates cannot create a reminder`() =
        runTest {
            for (interruption in listOf(null, "отмена", "/help")) {
                val turn = Conversation(night)
                turn.send("Напомни купить хлеб завтра утром", bind = true)
                if (interruption == null) {
                    turn.restart(night.plusSeconds(3600))
                } else {
                    turn.send(interruption)
                }
                assertEquals(texts.get("reply.topic_expired"), turn.send("1", 77L).text)
                assertTrue(turn.core.calls.isEmpty())
            }
        }

    private fun create(schedule: String) = tool("""{"text":"Купить хлеб","when":$schedule}""")

    private fun tool(args: String) = ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("a", "create_reminder", args)))

    private inner class Conversation(
        now: Instant,
        vararg model: ChatMessage,
    ) {
        val core = FakeCore(mapOf(user.chatId to user))
        val llm = FakeLlm(*model)
        private val store = InMemoryAgentStore()
        private val dialogs = FakeDialogs()
        private var clock = Clock.fixed(now, ZoneOffset.UTC)
        private var handler = handler()
        private var event = 0

        fun restart(now: Instant) {
            clock = Clock.fixed(now, ZoneOffset.UTC)
            handler = handler()
        }

        suspend fun send(
            text: String,
            replyTo: Long? = null,
            bind: Boolean = false,
            sourceTime: Instant? = null,
        ): BotReply {
            val incoming = Incoming("night-${++event}", user.chatId, text = text, replyMessageId = replyTo)
            store.beginEvent(EventSnapshot(incoming, user, null, dialogue = true))
            val reply = requireNotNull(handler.handleReply(user.chatId, text, incoming.id, replyTo, sourceTime))
            store.finishWithParts(incoming.id, reply)
            if (bind) {
                val part = reply.parts.single()
                ReminderReplyLinks(store, dialogs, clock).sent(incoming.id, user.chatId, 77, part.reply, part.operationKey)
            }
            store.delivered(incoming.id)
            return reply
        }

        private fun handler() =
            MessageHandler(
                core,
                llm,
                PromptBuilder.fromResources(texts),
                ReplyRenderer(texts),
                texts,
                clock,
                dialogs = dialogs,
                store = store,
            )
    }
}
