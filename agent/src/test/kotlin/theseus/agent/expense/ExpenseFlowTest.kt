package theseus.agent.expense

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import theseus.agent.core.CoreUser
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall
import theseus.agent.pipeline.MessageHandler
import theseus.agent.pipeline.MessageHandlerTest.FakeCore
import theseus.agent.pipeline.MessageHandlerTest.FakeLlm
import theseus.agent.pipeline.ReplyRenderer
import theseus.agent.prompt.PromptBuilder
import theseus.agent.system.InMemoryAgentStore
import theseus.agent.system.Incoming
import theseus.agent.system.RestReply
import theseus.agent.system.SystemCore
import theseus.agent.texts.Texts
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class ExpenseFlowTest {
    @Test
    fun `journal chunks respect the boundaries of individual entries`() {
        assertEquals(listOf("Дача\n1. Пляж", "2. Бензин"), wholeEntries(listOf("Дача", "1. Пляж", "2. Бензин"), 15))
    }

    @Test
    fun `backdated purchase uses original date and asks for composition after a change`() {
        val source = now.minusSeconds(86_400)
        val all = PurchaseIntent("Бензин", "100", payer = "я", all = true)
        assertEquals("2026-07-11", ExpenseDrafts(snapshot, source).purchase(all).string("date"))
        val changed = JsonObject(snapshot.obj("account") + ("members_changed_at" to JsonPrimitive(now.toString())))
        val revised = JsonObject(snapshot + ("account" to changed))
        val exception = assertThrows<ExpenseClarification> { ExpenseDrafts(revised, source).purchase(all) }
        assertEquals("backdated", exception.textKey)
        assertEquals("[10,11]", ExpenseDrafts(revised, source).purchase(all.copy(people = listOf("я", "Аня")))["people"].toString())
    }

    private val user = CoreUser(7, 42, "active", "Маша", "female", "Europe/Moscow")
    private val now = Instant.parse("2026-07-12T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val texts = Texts.load("texts/agent.properties")
    private val snapshot =
        json(
            """{"account":{"id":8,"name":"Дача","timezone":"Europe/Moscow","version":2,"owner_participant":10},
           "people":[{"id":10,"name":"Маша","active":true},{"id":11,"name":"Аня","active":true},{"id":12,"name":"Саша","active":true}],
           "categories":[],"total":100000,"count":1,"balances":[],"transfers":[],"by_category":[],"by_date":[]}""",
        )

    @Test
    fun `model turns a purchase batch into one card and restores the same submitted operation`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore()
            val intent =
                """{"action":"purchase","purchases":[
               {"description":"Пляж","amount":"500","perParticipant":true,"payer":"Саша","people":["я","Аня"]},
               {"description":"Бензин","amount":"2000","payer":"я","all":true,"except":["Саша"]}]}"""
            val llm = FakeLlm(ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("1", EXPENSE_TOOL, intent))))
            val card = requireNotNull(handler(llm, flow(core, store)).handleReply(user.chatId, "Пляж по 500 и бензин 2000", "message"))
            assertTrue(card.text.contains("1 000 ₽"))
            assertTrue(core.commits.isEmpty())
            val preview = core.requests.single { it.boolean("preview") }
            val drafts = preview.rows("purchases")
            assertEquals(2, drafts.size)
            assertTrue(drafts[0].boolean("per_participant"))
            assertEquals("[10,11]", drafts[1]["people"].toString())
            val data =
                card.buttons
                    .single()
                    .first()
                    .data
            val first = flow(core, store).callback(Incoming("callback1", user.chatId, callback = data), user)
            val repeated = flow(core, store).callback(Incoming("callback2", user.chatId, callback = data), user)
            assertTrue(first.text.contains("Сохранил"))
            assertEquals(first.text, repeated.text)
            assertEquals(1, core.commits.size)
            assertEquals(1, llm.requests.size)
        }

    @Test
    fun `ambiguous account asks selection and cancellation prevents a later confirm`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore(ambiguous = true)
            val flow = flow(core, store)
            val intent = """{"action":"purchase","purchases":[{"description":"Продукты","amount":"500","payer":"я","all":true}]}"""
            val selection = flow.intent(user, "message", intent, null, now)
            assertEquals(2, selection.buttons.size)
            assertTrue(core.requests.none { it.boolean("preview") })
            val button = selection.buttons.first().single()
            val draft = flow.callback(Incoming("picked", user.chatId, callback = button.data), user)
            val (accept, cancel) = draft.buttons.single()
            assertTrue(flow.callback(Incoming("cancel", user.chatId, callback = cancel.data), user).text.contains("Отменил"))
            assertTrue(flow.callback(Incoming("confirm", user.chatId, callback = accept.data), user).text.contains("Отменил"))
            assertTrue(core.commits.isEmpty())
        }

    @Test
    fun `expired cards and reminder requests cannot write an expense`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore()
            val intent = """{"action":"purchase","purchases":[{"description":"Еда","amount":"500","payer":"я","all":true}]}"""
            val draft = flow(core, store).intent(user, "message", intent, null, now)
            val expired = flow(core, store, Clock.fixed(now.plusSeconds(3600), ZoneOffset.UTC))
            val reply =
                expired.callback(
                    Incoming(
                        "expired",
                        user.chatId,
                        callback =
                            draft.buttons
                                .single()
                                .first()
                                .data,
                    ),
                    user,
                )
            assertTrue(reply.text.contains("карточка"))
            val llm = FakeLlm(ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("1", EXPENSE_TOOL, intent))))
            val before = core.requests.size
            handler(llm, flow(core, store)).handleReply(user.chatId, "Напомни заплатить 500", "reminder")
            assertEquals(before, core.requests.size)
            assertTrue(core.commits.isEmpty())
        }

    @Test
    fun `ambiguous language routes to expense tools in a separate model round`() =
        runTest {
            val routed = ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("1", EXPENSE_ROUTE, "{}")))
            val query = ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("2", EXPENSE_TOOL, """{"action":"view"}""")))
            val llm = FakeLlm(routed, query)
            val reply =
                requireNotNull(handler(llm, flow(FixtureCore(), InMemoryAgentStore())).handleReply(user.chatId, "Сведи наш котёл", "route"))
            assertTrue(reply.text.contains("Дача"))
            assertTrue(llm.requests[0].tools.any { it.name == EXPENSE_ROUTE })
            assertTrue(llm.requests[0].tools.none { it.name == EXPENSE_TOOL })
            assertTrue(llm.requests[1].tools.none { it.name == "create_reminder" })
            assertTrue(llm.requests[1].tools.any { it.name == EXPENSE_TOOL })
        }

    @Test
    fun `monthly archive asks confirmation and keeping an account answers both copies`() =
        runTest {
            val core = FixtureCore()
            val flow = flow(core, InMemoryAgentStore())
            val archive = flow.callback(Incoming("month-archive", user.chatId, callback = "xm:a:8"), user)
            assertTrue(archive.text.contains("Убрать счёт в архив"))
            assertTrue(core.commits.isEmpty())
            val keep = flow.callback(Incoming("month-keep", user.chatId, callback = "xm:k:8"), user)
            assertTrue(keep.text.contains("Оставил счёт открытым"))
            val duplicate = flow.callback(Incoming("month-copy", user.chatId, callback = "xm:k:8"), user)
            assertTrue(duplicate.text.contains("вопрос уже обработан"))
            val retry = flow.callback(Incoming("month-keep", user.chatId, callback = "xm:k:8"), user)
            assertEquals(keep.text, retry.text)
            assertEquals(1, core.commits.size)
        }

    @Test
    fun `button and text produce the same summary and journal links are owner scoped`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore()
            val flow = flow(core, store)
            val brief = flow.intent(user, "message", """{"action":"view","view":"brief"}""", null, now)
            val clicked =
                flow.callback(
                    Incoming(
                        "view",
                        user.chatId,
                        callback =
                            brief.buttons
                                .first()
                                .first()
                                .data,
                    ),
                    user,
                )
            assertEquals(brief.text, clicked.text)
            val journal = flow.intent(user, "journal", """{"action":"journal"}""", null, now)
            val key = journal.parts.single().operationKey
            flow.sent(user.id, user.chatId, 501, key)
            assertEquals(8L, flow.link(user, 501)?.account)
            assertFalse(flow.link(user.copy(id = 9), 501) != null)
        }

    private fun flow(
        core: FixtureCore,
        store: InMemoryAgentStore,
        time: Clock = clock,
    ) = ExpenseFlow(core, store, time)

    private fun handler(
        llm: FakeLlm,
        flow: ExpenseFlow,
    ) = MessageHandler(
        FakeCore(mapOf(user.chatId to user)),
        llm,
        PromptBuilder.fromResources(texts),
        ReplyRenderer(texts),
        texts,
        clock,
        expenses = flow,
    )

    private inner class FixtureCore(
        private val ambiguous: Boolean = false,
    ) : SystemCore {
        val requests = mutableListOf<JsonObject>()
        val commits = mutableListOf<UUID>()
        private var monthlyPending = true

        override suspend fun request(
            method: String,
            path: String,
            body: JsonObject?,
            operationId: UUID?,
        ): RestReply {
            val request = requireNotNull(body)
            requests += request
            val response =
                when {
                    request.string("action") == "monthly_status" -> json("""{"pending":$monthlyPending}""")
                    request.string("action") == "monthly_keep" -> {
                        monthlyPending = false
                        json("""{"kept":true}""")
                    }
                    request.string("action") == "accounts" ->
                        if (ambiguous) {
                            json("""{"accounts":[{"id":8,"name":"Дача"},{"id":9,"name":"Дорога"}]}""")
                        } else {
                            json("""{"accounts":[{"id":8,"name":"Дача"}]}""")
                        }
                    request.boolean("preview") ->
                        json(
                            """{"snapshot":$snapshot,"after":[{"kind":"purchase","date":"2026-07-12","description":"Пляж",
                       "payer":12,"total":100000,"shares":[{"person":10,"kopecks":50000},{"person":11,"kopecks":50000}]}]}""",
                        )
                    else -> snapshot
                }
            if (operationId != null) commits += operationId
            return RestReply(200, response)
        }
    }
}

private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
