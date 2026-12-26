package theseus.agent.pipeline

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theseus.agent.core.CoreUser
import theseus.agent.dialog.DialogEntry
import theseus.agent.dialog.DialogSession
import theseus.agent.dialog.DialogStore
import theseus.agent.dialog.ListReference
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.ContextBudget
import theseus.agent.llm.LlmRequest
import theseus.agent.llm.Role
import theseus.agent.llm.ToolDefinition
import theseus.agent.prompt.PromptBuilder
import theseus.agent.texts.Texts
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

internal class FakeDialogs : DialogStore {
    private val replyLists = mutableMapOf<Pair<Long, Long>, List<ListReference>>()

    override suspend fun rememberReplyList(
        userId: Long,
        messageId: Long,
        items: List<ListReference>,
        now: Instant,
    ) {
        replyLists.putIfAbsent(userId to messageId, items)
    }

    override suspend fun replyList(
        userId: Long,
        messageId: Long,
        now: Instant,
    ) = replyLists[userId to messageId]

    val replyTargets = mutableMapOf<Pair<Long, Long>, theseus.agent.dialog.ReminderReplyTarget>()

    override suspend fun rememberReply(
        userId: Long,
        messageId: Long,
        target: theseus.agent.dialog.ReminderReplyTarget,
        now: Instant,
    ) {
        replyTargets.putIfAbsent(userId to messageId, target)
    }

    override suspend fun replyTarget(
        userId: Long,
        messageId: Long,
        now: Instant,
    ) = replyTargets[userId to messageId]

    var session = DialogSession(1, null, emptyList(), emptyList())
    private val events = mutableSetOf<String>()
    var summarizedUntil: Long? = null

    override suspend fun open(
        userId: Long,
        chatId: Long,
        now: Instant,
    ): DialogSession = session

    override suspend fun append(
        sessionId: Long,
        userId: Long,
        eventId: String,
        role: Role,
        content: String,
        now: Instant,
    ) {
        if (events.add("$eventId:$role")) {
            session =
                session.copy(entries = session.entries + DialogEntry((session.entries.size + 1).toLong(), role, content, eventId))
        }
    }

    override suspend fun summarize(
        sessionId: Long,
        summary: String,
        untilId: Long,
    ) {
        summarizedUntil = untilId
        session = session.copy(summary = summary, entries = session.entries.filter { it.id > untilId })
    }

    override suspend fun references(
        sessionId: Long,
        references: List<ListReference>,
    ) {
        session = session.copy(references = references)
    }

    override suspend fun cleanup(now: Instant) = Unit

    override suspend fun completeEvent(
        userId: Long,
        eventId: String,
        content: String,
        now: Instant,
    ) {
        append(session.id, userId, eventId, Role.ASSISTANT, content, now)
    }
}

internal fun productionTools(): List<ToolDefinition> {
    val relative = Path.of("../core/src/main/resources/mcp")
    val resources = if (Files.exists(relative)) relative else Path.of("core/src/main/resources/mcp")
    return listOf(
        "create_reminder",
        "list_reminders",
        "find_reminders",
        "get_reminder",
        "update_reminder",
        "delete_reminder",
        "snooze_reminder",
        "pause_reminder",
        "resume_reminder",
    ).map { name ->
        ToolDefinition(
            name,
            Files.readString(resources.resolve("$name.md")),
            Json.parseToJsonElement(Files.readString(resources.resolve("$name.schema.json"))).jsonObject,
        )
    }
}

class ConversationMemoryTest {
    private val texts = Texts.load("texts/agent.properties")

    @Test fun `malformed reference number never resolves a target`() {
        val store = FakeDialogs().apply { session = session.copy(references = listOf(ListReference(42))) }
        val memory = ConversationMemory(store, texts)
        for (arguments in listOf("""{"number":"1"}""", """{"number":{}}""", """{"number":0}""", """{"number":1,"user_id":2}""")) {
            assertEquals(
                texts.get("reply.reference_missing"),
                memory.resolve(store.session, Json.parseToJsonElement(arguments).jsonObject).reply?.text,
            )
        }
    }

    @Test fun `summary compresses contiguous old prefix and preserves recent text window`() =
        runTest {
            val store = FakeDialogs()
            store.session =
                store.session.copy(
                    entries =
                        (1..30).map {
                            DialogEntry(
                                it.toLong(),
                                if (it % 2 ==
                                    1
                                ) {
                                    Role.USER
                                } else {
                                    Role.ASSISTANT
                                },
                                "Сообщение $it",
                            )
                        },
                )
            val memory = ConversationMemory(store, texts)
            val history =
                memory.history(store.session) { request ->
                    assertEquals("summary", request.role)
                    assertEquals(Role.ASSISTANT, request.messages.last().role)
                    assertEquals(1000, request.maxOutputTokens)
                    assertTrue(request.tools.isEmpty())
                    "Саммари".repeat(500)
                }
            assertEquals(10L, store.summarizedUntil)
            assertEquals("Сообщение 12", history[1].content)
            assertTrue(ContextBudget.size(history.first().content!!) <= 1000)
            assertEquals("Сообщение 30", history.last().content)
            assertEquals(20, history.size)
        }

    @Test fun `a cold start includes the last assistant reply and expands on the next turn`() =
        runTest {
            val store = FakeDialogs()
            val memory = ConversationMemory(store, texts)
            val previous = (1..19).map { ChatMessage(if (it % 2 == 0) Role.USER else Role.ASSISTANT, "текст $it") }
            val cold = store.session.copy(priorText = previous.takeLast(9))
            assertEquals(previous.takeLast(9), memory.history(cold) { error("Старая сессия не суммируется") })
            val current = listOf(DialogEntry(20, Role.USER, "привет"), DialogEntry(21, Role.ASSISTANT, "Привет!"))
            val warm = store.session.copy(priorText = previous.takeLast(17), entries = current)
            assertEquals(previous.takeLast(17) + current.map { it.message() }, memory.history(warm) { error("Не нужно саммари") })
        }

    @Test fun `number resolves exact repeated occurrence and replacing list clears old numbers`() =
        runTest {
            val store = FakeDialogs()
            val memory = ConversationMemory(store, texts)
            memory.rememberList(
                store.session,
                """{"reminders":[{"id":42}],"occurrences":[
                    {"reminder_id":42,"at_local":"2026-11-16T09:00"},
                    {"reminder_id":42,"at_local":"2026-11-17T09:00"}]}""",
            )
            val result = memory.resolve(store.session, Json.parseToJsonElement("{\"number\":2}").jsonObject)
            assertTrue(result.result!!.text.contains("2026-11-17T09:00"))
            memory.rememberList(store.session, """{"reminders":[]}""")
            assertEquals(
                texts.get("reply.reference_missing"),
                memory.resolve(store.session, Json.parseToJsonElement("{\"number\":2}").jsonObject).reply?.text,
            )
        }

    @Test fun `full production prompt and all tools leave room for current user and summary`() {
        val tools =
            productionTools().map(TurnTools::compact) +
                DialogReplies(texts).definition + ConversationMemory(FakeDialogs(), texts).referenceTool
        val user = CoreUser(1, 1, "active", "Тест", "unspecified", "Asia/Yekaterinburg")
        val system = ChatMessage(Role.SYSTEM, PromptBuilder.fromResources(texts).system(user, Instant.parse("2026-12-20T09:48:00Z")))
        val question = ChatMessage(Role.USER, "покажи все счета")
        val summary = ChatMessage(Role.USER, "s".repeat(1000))
        val categories =
            ChatMessage(
                Role.USER,
                """{"last_view":"accounts","active_accounts":[{"name":"Дача","categories":["Еда","Транспорт"]}]}""",
            )
        for (create in listOf(false, true)) {
            val definitions = tools + theseus.agent.expense.expenseDefinition()
            val current = if (create) ChatMessage(Role.USER, "заведи дачу. я и Маша. я 1000 продукты") else question
            val base = LlmRequest(listOf(system, current), definitions)
            val withSummary = base.copy(messages = listOf(system, summary, question))
            val withHistory =
                base.copy(
                    messages =
                        listOf(
                            system,
                            summary,
                            ChatMessage(Role.USER, "Мои счета"),
                            ChatMessage(Role.ASSISTANT, "Общие расходы"),
                            categories,
                            question,
                        ),
                )
            assertTrue(ContextBudget.fits(base, 13000))
            assertTrue(ContextBudget.fits(withHistory))
            val nightSystem = system.copy(content = "${system.content}\n${texts.get("context.reminder_date")}")
            assertTrue(ContextBudget.fits(withHistory.copy(messages = listOf(nightSystem) + withHistory.messages.drop(1))))
            println(
                "Бюджет main, create=$create: ${ContextBudget.estimate(
                    base,
                )}, ${ContextBudget.estimate(withSummary)}, ${ContextBudget.estimate(withHistory)}",
            )
        }
    }
}
