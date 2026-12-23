package theseus.agent.telegram

import dev.inmo.tgbotapi.bot.TelegramBot
import dev.inmo.tgbotapi.requests.send.SendTextMessage
import dev.inmo.tgbotapi.types.MessageId
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import theseus.agent.core.CoreUser
import theseus.agent.dialog.ReminderReplyTarget
import theseus.agent.pipeline.FakeDialogs
import theseus.agent.system.BotReply
import theseus.agent.system.EventSnapshot
import theseus.agent.system.InMemoryAgentStore
import theseus.agent.system.Incoming
import theseus.agent.system.Outgoing
import theseus.agent.system.ReminderReplyLinks
import theseus.agent.system.ReplyPart
import theseus.agent.system.RestReply
import theseus.agent.system.TopicExpectations
import theseus.agent.system.finishWithParts
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class TelegramReplyLinksTest {
    @Test fun `telegram sends an empty final line for plain and formatted replies`() =
        runTest {
            val bot = mockk<TelegramBot>()
            coEvery { bot.execute(any<SendTextMessage>()) } returns mockk { every { messageId } returns MessageId(777) }
            val runner = TelegramBotRunner(bot, mockk(), mockk(), InMemoryAgentStore(), mockk(), 1)
            runner.send(42, BotReply("Готово\n"), "plain")
            val formatted = BotReply("Счёт")
            runner.send(42, formatted.copy(parts = listOf(ReplyPart(formatted, html = "<b>Счёт</b>"))), "formatted")
            coVerify(exactly = 1) { bot.execute(match<SendTextMessage> { it.text == "Готово\n\u200B" }) }
            coVerify(exactly = 1) { bot.execute(match<SendTextMessage> { it.text == "<b>Счёт</b>\n\u200B" }) }
        }

    @Test fun `telegram returned message id is persisted for creation receipt`() =
        runTest {
            val now = Instant.parse("2026-11-02T07:15:00Z")
            val clock = Clock.fixed(now, ZoneOffset.UTC)
            val user = CoreUser(7, 4242, "active", "Анна", "female", "Europe/Moscow")
            val store = InMemoryAgentStore()
            val dialogs = FakeDialogs()
            store.beginEvent(EventSnapshot(Incoming("created", user.chatId), user, null, dialogue = true))
            val op = Outgoing(UUID.randomUUID(), "created:tool:0", "MCP", "create_reminder", JsonObject(emptyMap()), user.id)
            store.beginOperation(op)
            store.finishOperation(
                op.id,
                RestReply(
                    200,
                    Json
                        .parseToJsonElement(
                            """{"status":"created","reminder":{"id":17,"kind":"recurring","timezone":"Europe/Moscow"}}""",
                        ).jsonObject,
                ),
            )
            val bot = mockk<TelegramBot>()
            coEvery { bot.execute(any<SendTextMessage>()) } returns mockk { every { messageId } returns MessageId(777) }
            val runner =
                TelegramBotRunner(
                    bot,
                    mockk(),
                    mockk(),
                    store,
                    mockk(),
                    1,
                    replyLinks = ReminderReplyLinks(store, dialogs, clock),
                )
            runner.send(user.chatId, BotReply("Поставил: «Погладить кота» — ежедневно в 10:00."), "created")
            assertEquals(ReminderReplyTarget(17, "recurring", "Europe/Moscow"), dialogs.replyTarget(user.id, 777, now))
        }

    @Test fun `telegram returned message id binds domain expectation only for its owner and chat`() =
        runTest {
            val now = Instant.parse("2026-11-02T07:15:00Z")
            val clock = Clock.fixed(now, ZoneOffset.UTC)
            val user = CoreUser(7, 4242, "active", "Анна", "female", "Europe/Moscow")
            val store = InMemoryAgentStore()
            val expected = TopicExpectations(store)
            val eventId = "choose-topic"
            val reply = expected.askDeleteAll(BotReply("Ты про счета или напоминания?"), now)
            store.beginEvent(EventSnapshot(Incoming(eventId, user.chatId), user, null, dialogue = true))
            store.finishWithParts(eventId, reply)
            val bot = mockk<TelegramBot>()
            coEvery { bot.execute(any<SendTextMessage>()) } returns mockk { every { messageId } returns MessageId(777) }
            val runner =
                TelegramBotRunner(
                    bot,
                    mockk(),
                    mockk(),
                    store,
                    mockk(),
                    1,
                    replyLinks = ReminderReplyLinks(store, FakeDialogs(), clock),
                )
            runner.send(user.chatId, reply, eventId)
            assertEquals(null, expected.recent(user, eventId))
            store.delivered(eventId)
            assertEquals(eventId, expected.source(user, 777))
            for (other in listOf(user.copy(id = 8), user.copy(chatId = 4243))) {
                assertEquals(null, expected.source(other, 777))
                assertEquals(null, expected.recent(other, eventId))
            }
        }
}
