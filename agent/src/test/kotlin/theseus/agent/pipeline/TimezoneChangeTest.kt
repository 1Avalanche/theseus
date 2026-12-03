package theseus.agent.pipeline

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theseus.agent.core.CoreUser
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall
import theseus.agent.prompt.PromptBuilder
import theseus.agent.texts.Texts
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class TimezoneChangeTest {
    private val texts = Texts.load("texts/agent.properties")
    private val owner = CoreUser(7, 4242, "active", "Аня", "female", "Europe/Moscow")
    private val clock = Clock.fixed(Instant.parse("2026-11-02T07:15:00Z"), ZoneOffset.UTC)

    @Test
    fun `timezone answer uses latest own profile despite outdated dialogue history`() =
        runTest {
            val users = mutableMapOf(owner.chatId to owner)
            val core = MessageHandlerTest.FakeCore(users)
            val dialogs =
                FakeDialogs().apply {
                    session = session.copy(summary = "Пользователь в Europe/Berlin")
                }
            val llm =
                MessageHandlerTest.FakeLlm(
                    *Array(2) {
                        ChatMessage(
                            Role.ASSISTANT,
                            null,
                            toolCalls =
                                listOf(
                                    ToolCall("current-$it", "assistant_reply", """{"topic":"current_timezone"}"""),
                                ),
                        )
                    },
                )
            val handler =
                MessageHandler(
                    core,
                    llm,
                    PromptBuilder.fromResources(texts),
                    ReplyRenderer(texts),
                    texts,
                    clock,
                    dialogs = dialogs,
                )
            assertEquals(
                "В настройках твой часовой пояс — Europe/Moscow.",
                handler.handle(owner.chatId, "часовой пояс", "current-before"),
            )
            users[owner.chatId] = owner.copy(timezone = "Asia/Yekaterinburg")
            assertEquals(
                "В настройках твой часовой пояс — Asia/Yekaterinburg.",
                handler.handle(owner.chatId, "какое время в настройках?", "current-after"),
            )
            assertTrue(core.calls.isEmpty())
        }

    @Test
    fun `natural timezone request opens deterministic selection without mcp mutation`() =
        runTest {
            val core = MessageHandlerTest.FakeCore(mapOf(owner.chatId to owner))
            val store = theseus.agent.system.InMemoryAgentStore()
            val onboarding =
                theseus.agent.system.Onboarding(
                    store,
                    theseus.agent.system.OutgoingOperations(store) { _, _, _, _ -> error("Нет изменения до подтверждения") },
                    texts,
                    clock,
                    listOf("Москва" to "Europe/Moscow"),
                )
            val llm =
                MessageHandlerTest.FakeLlm(
                    ChatMessage(
                        Role.ASSISTANT,
                        null,
                        toolCalls =
                            listOf(
                                ToolCall("zone", "assistant_reply", """{"topic":"change_timezone"}"""),
                            ),
                    ),
                )
            val handler =
                MessageHandler(
                    core,
                    llm,
                    PromptBuilder.fromResources(texts),
                    ReplyRenderer(texts),
                    texts,
                    clock,
                    onboarding = onboarding,
                )
            val reply = handler.handleReply(owner.chatId, "Измени мой часовой пояс", "change-zone")!!
            assertEquals(texts.get("timezone.choose"), reply.text)
            assertTrue(reply.buttons.isNotEmpty())
            assertTrue(store.proposal(owner.id) != null)
            assertTrue(core.calls.isEmpty())
        }
}
