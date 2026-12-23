package theseus.agent.telegram

import dev.inmo.tgbotapi.bot.TelegramBot
import dev.inmo.tgbotapi.requests.send.SendAction
import dev.inmo.tgbotapi.requests.send.SendTextMessage
import dev.inmo.tgbotapi.types.MessageId
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theseus.agent.core.CoreUser
import theseus.agent.pipeline.MessageHandler
import theseus.agent.system.BotReply
import theseus.agent.system.EventSnapshot
import theseus.agent.system.InMemoryAgentStore
import theseus.agent.system.Incoming
import theseus.agent.system.ReminderReplyLinks
import theseus.agent.system.SystemHandler
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class TelegramTypingTest {
    private val user = CoreUser(7, 4242, "active", "Анна", "female", "Europe/Moscow")
    private val input = Incoming("message:4242:1", user.chatId, "что ты умеешь?")
    private val store = InMemoryAgentStore()
    private val bot = mockk<TelegramBot>()
    private val handler = mockk<MessageHandler>()
    private val system =
        mockk<SystemHandler> {
            coEvery { handle(input) } returns null
            coEvery { beginDialogue(input) } coAnswers {
                store.beginEvent(EventSnapshot(input, user, null, dialogue = true))
            }
        }

    @Test
    fun `typing refreshes during response preparation and sending then stops before reply bookkeeping`() =
        runTest {
            val typingTimes = mutableListOf<Long>()
            coEvery { bot.execute(any<SendAction>()) } coAnswers {
                typingTimes += currentTime
            }
            coEvery { handler.handleReply(user.chatId, requireNotNull(input.text), input.id, null, null) } coAnswers {
                delay(5_500)
                BotReply("Напоминания и счета.")
            }
            coEvery { bot.execute(any<SendTextMessage>()) } coAnswers {
                delay(2_000)
                mockk { every { messageId } returns MessageId(777) }
            }
            val links = mockk<ReminderReplyLinks>()
            coEvery { links.sent(input.id, user.chatId, 777, any(), any()) } coAnswers { delay(4_000) }

            TelegramBotRunner(bot, handler, system, store, mockk(), 1, replyLinks = links).process(input)

            assertEquals(listOf(0L, 3_000L, 6_000L), typingTimes)
            assertTrue(requireNotNull(store.findEvent(input.id)).delivered)
        }

    @Test
    fun `typing failure does not block the reply`() =
        runTest {
            coEvery { bot.execute(any<SendAction>()) } throws IOException()
            coEvery { handler.handleReply(user.chatId, requireNotNull(input.text), input.id, null, null) } coAnswers {
                delay(1_500)
                BotReply("Напоминания и счета.")
            }
            coEvery { bot.execute(any<SendTextMessage>()) } returns mockk { every { messageId } returns MessageId(777) }

            TelegramBotRunner(bot, handler, system, store, mockk(), 1).process(input)

            coVerify(exactly = 1) { bot.execute(any<SendAction>()) }
            coVerify(exactly = 1) { bot.execute(any<SendTextMessage>()) }
            assertTrue(requireNotNull(store.findEvent(input.id)).delivered)
        }
}
