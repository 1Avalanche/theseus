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
import theseus.agent.dialog.DialogEntry
import theseus.agent.dialog.DialogStore
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall
import theseus.agent.pipeline.FakeDialogs
import theseus.agent.pipeline.MessageHandler
import theseus.agent.pipeline.MessageHandlerTest.FakeCore
import theseus.agent.pipeline.MessageHandlerTest.FakeLlm
import theseus.agent.pipeline.ReplyRenderer
import theseus.agent.prompt.PromptBuilder
import theseus.agent.system.EventSnapshot
import theseus.agent.system.InMemoryAgentStore
import theseus.agent.system.Incoming
import theseus.agent.system.RestReply
import theseus.agent.system.SystemCore
import theseus.agent.system.finishWithParts
import theseus.agent.texts.Texts
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class ExpenseFlowTest {
    @Test
    fun `deleting either status requires confirmation and only submits once`() =
        runTest {
            val raw = """{"action":"delete_account","account":"Дача"}"""
            for (archived in listOf(false, true)) {
                val core = FixtureCore(archived = archived)
                val flow = flow(core, InMemoryAgentStore())
                val named = if (archived) ExpenseLink(8) else null
                val card = flow.intent(user, "delete", raw, named, now, allowDelete = true)
                assertTrue(card.text.contains("Записей в журнале: 1"))
                assertTrue(card.text.contains("Непогашенных долгов нет"))
                assertTrue(core.commits.isEmpty())
                val button = card.buttons.single().first()
                assertEquals("Удалить навсегда", button.text)
                val first = flow.callback(Incoming("delete-first", user.chatId, callback = button.data), user)
                val replay = flow.callback(Incoming("delete-replay", user.chatId, callback = button.data), user)
                assertEquals("Удалил счёт и его историю.", first.text)
                assertEquals(first.text, replay.text)
                assertEquals(1, core.commits.size)
            }
        }

    @Test
    fun `model cannot turn a request to remove a purchase into account deletion`() =
        runTest {
            val core = FixtureCore()
            val llm =
                FakeLlm(
                    ChatMessage(
                        Role.ASSISTANT,
                        null,
                        listOf(
                            ToolCall("1", EXPENSE_TOOL, """{"action":"delete_account","account":"Дача"}"""),
                        ),
                    ),
                )
            val result =
                requireNotNull(
                    handler(llm, flow(core, InMemoryAgentStore()))
                        .handleReply(user.chatId, "удали покупку из счета Дача", "delete"),
                )
            assertTrue(result.buttons.isEmpty())
            assertTrue(core.requests.none { it.string("action") == "delete_account" })
        }

    @Test
    fun `short expense messages and explicit reminder requests select different tools`() {
        val flow = flow(FixtureCore(), InMemoryAgentStore())
        assertTrue(flow.separateTools("аня - 3000 еда", null))
        assertTrue(flow.separateTools("сколько с меня", null))
        assertFalse(flow.separateTools("напомни завтра оплатить счет", null))
    }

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
    fun `a purchase message cannot repeat a previous account creation`() =
        runTest {
            val create =
                ToolCall("1", EXPENSE_TOOL, """{"action":"create","name":"Дача","names":["Маша","Аня","Саша"],"ownerPosition":0}""")
            val purchase =
                ToolCall(
                    "2",
                    EXPENSE_TOOL,
                    """{"action":"purchase","purchases":[{"description":"бензин туда","amount":"2000","payer":"я"},
                    {"description":"бензин обратно","amount":"500","payer":"я"}]}""",
                )
            for (text in listOf("я за бензин 2000 туда и 500 обратно", "в дачу запиши - я за бензин 2000 туда и 500 обратно")) {
                val core = FixtureCore()
                val llm =
                    FakeLlm(
                        ChatMessage(Role.ASSISTANT, null, listOf(create)),
                        ChatMessage(Role.ASSISTANT, null, listOf(purchase)),
                    )
                val reply = requireNotNull(handler(llm, flow(core, InMemoryAgentStore())).handleReply(user.chatId, text, "message"))
                assertTrue(reply.buttons.isNotEmpty())
                val batch = core.requests.single { it.boolean("preview") }.rows("purchases")
                assertEquals(listOf(200_000L, 50_000L), batch.map { it.number("kopecks") })
                assertTrue(batch.all { it["people"].toString() == "[10,11,12]" })
                assertTrue(core.commits.isEmpty())
                assertEquals(2, llm.requests.size)
                assertFalse(
                    llm.requests[0]
                        .tools
                        .single { it.name == EXPENSE_TOOL }
                        .parameters
                        .toString()
                        .contains("\"create\""),
                )
                assertTrue(
                    llm.requests[1]
                        .messages
                        .last()
                        .content
                        .orEmpty()
                        .contains(text),
                )
            }
        }

    @Test
    fun `plain split reply resolves the saved draft without changing amounts or requiring a quote`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore()
            val flow = flow(core, store)
            val raw = """{"action":"purchase","purchases":[{"description":"бензин","amount":"2000","payer":"я","count":2}]}"""
            val draft = flow.intent(user, "first", raw, null, now)
            assertTrue(draft.text.contains("На кого разделить"))
            store.beginEvent(EventSnapshot(Incoming("first", user.chatId), user, null))
            store.finishWithParts("first", draft)
            store.delivered("first")
            val dialogs =
                FakeDialogs().apply {
                    session = session.copy(entries = listOf(DialogEntry(1, Role.ASSISTANT, draft.text, "first")))
                }
            val llm = FakeLlm()
            val resumed = requireNotNull(handler(llm, flow, dialogs).handleReply(user.chatId, "на всех", "second"))
            assertTrue(resumed.buttons.isNotEmpty())
            val purchase =
                core.requests
                    .single { it.boolean("preview") }
                    .rows("purchases")
                    .single()
            assertEquals(200_000L, purchase.number("kopecks"))
            assertEquals("[10,11,12]", purchase["people"].toString())
            assertTrue(core.commits.isEmpty())
            assertTrue(llm.requests.isEmpty())
        }

    @Test
    fun `archived purchase restores the draft only after reopening`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore(archived = true)
            val flow = flow(core, store)
            val raw = """{"action":"purchase","purchases":[{"description":"бензин","amount":"2000","payer":"я"}]}"""
            val draft = flow.intent(user, "archive", raw, ExpenseLink(8), now)
            assertTrue(draft.text.contains("в архиве"))
            assertTrue(core.requests.none { it.boolean("preview") })
            val reopened =
                flow.callback(
                    Incoming(
                        "open",
                        user.chatId,
                        callback =
                            draft.buttons
                                .single()
                                .first()
                                .data,
                    ),
                    user,
                )
            assertTrue(reopened.buttons.isNotEmpty())
            assertEquals(1, core.commits.size)
            assertEquals(
                200_000L,
                core.requests
                    .single { it.boolean("preview") }
                    .rows("purchases")
                    .single()
                    .number("kopecks"),
            )
        }

    @Test
    fun `model receives real categories and selected category is saved by id`() =
        runTest {
            val core = FixtureCore(categorized = true)
            val model =
                ToolCall(
                    "1",
                    EXPENSE_TOOL,
                    """{"action":"purchase","purchases":[{"description":"бензин","amount":"2000","payer":"я","category":"Транспорт"}]}""",
                )
            val llm = FakeLlm(ChatMessage(Role.ASSISTANT, null, listOf(model)))
            handler(llm, flow(core, InMemoryAgentStore())).handleReply(user.chatId, "я за бензин 2000", "message")
            assertTrue(
                llm.requests
                    .single()
                    .messages
                    .last()
                    .content
                    .orEmpty()
                    .contains("Транспорт"),
            )
            assertEquals(
                11L,
                core.requests
                    .single { it.boolean("preview") }
                    .rows("purchases")
                    .single()
                    .number("category"),
            )
        }

    @Test
    fun `default split card is compact while the journal keeps shares`() =
        runTest {
            val core = FixtureCore(fullSplit = true)
            val raw = """{"action":"purchase","purchases":[{"description":"Пляж","amount":"1000","payer":"Саша"}]}"""
            val reply = flow(core, InMemoryAgentStore()).intent(user, "message", raw, null, now)
            assertEquals("Счёт: Дача\n2026-07-12 · Пляж · 1 000 ₽ · Без категории\nОплата: Саша", reply.text)
        }

    @Test
    fun `explicit creation shows confirmation but repeated hallucinated creation cannot issue a card`() =
        runTest {
            val create =
                ToolCall("1", EXPENSE_TOOL, """{"action":"create","name":"Дача","names":["Маша","Аня","Саша"],"ownerPosition":0}""")
            val turn = ChatMessage(Role.ASSISTANT, null, listOf(create))
            val core = FixtureCore()
            val store = InMemoryAgentStore()
            val explicit =
                handler(FakeLlm(turn), flow(core, store))
                    .handleReply(user.chatId, "заведи нам счет на дачу. я (маша), аня и саша", "open")
            assertTrue(requireNotNull(explicit).buttons.isNotEmpty())
            val repeated = handler(FakeLlm(turn, turn), flow(core, store)).handleReply(user.chatId, "аня - 3000 еда", "food")
            assertTrue(requireNotNull(repeated).buttons.isEmpty())
            assertTrue(repeated.text.contains("Что записать в расходы?"))
            assertTrue(core.commits.isEmpty())
        }

    @Test
    fun `empty summary has no settlement message but an actual settled account does`() {
        val render = ExpenseRender(Texts.load("expense/texts.properties"))
        val empty = JsonObject(snapshot + mapOf("count" to JsonPrimitive(0), "total" to JsonPrimitive(0)))
        assertTrue(render.summary(empty, "brief").endsWith("Покупок пока нет."))
        assertTrue(render.summary(snapshot, "brief").endsWith("Все рассчитались."))
        val withRepayments = JsonObject(empty + ("balances" to Json.parseToJsonElement("""[{"sent":100}]""")))
        assertTrue(render.summary(withRepayments, "brief").endsWith("Все рассчитались."))
    }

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
    fun `a purchase prefers the open account over its archived namesake`() =
        runTest {
            val core = FixtureCore(archivedNamesake = true)
            val expense =
                ToolCall(
                    "1",
                    EXPENSE_TOOL,
                    """{"action":"purchase","account":"Дача","purchases":[{"description":"еда","amount":"3000","payer":"Аня"}]}""",
                )
            val llm = FakeLlm(ChatMessage(Role.ASSISTANT, null, listOf(expense)))
            val reply =
                requireNotNull(
                    handler(llm, flow(core, InMemoryAgentStore()))
                        .handleReply(user.chatId, "добавь в Дачу: аня - 3000 еда", "message"),
                )
            assertTrue(reply.text.startsWith("Счёт: Дача"))
            assertFalse(core.requests.any { it.string("action") == "archive_list" })
            assertEquals(8L, core.requests.single { it.boolean("preview") }.number("account"))
        }

    @Test
    fun `text reply selects the first active account from the saved list without invoking the model`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore(ambiguous = true)
            val flow = flow(core, store)
            val intent = """{"action":"purchase","purchases":[{"description":"еда","amount":"3000","payer":"Аня"}]}"""
            val choice = flow.intent(user, "choose", intent, null, now)
            flow.sent(user.id, user.chatId, 501, choice.parts.single().operationKey)
            val llm = FakeLlm()
            val reply = requireNotNull(handler(llm, flow).handleReply(user.chatId, "к первому, активному", "reply", 501))
            assertTrue(reply.text.startsWith("Счёт: Дача"))
            assertEquals(8L, core.requests.single { it.boolean("preview") }.number("account"))
            assertTrue(llm.requests.isEmpty())
            assertTrue(core.commits.isEmpty())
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
        dialogs: DialogStore? = null,
    ) = MessageHandler(
        FakeCore(mapOf(user.chatId to user)),
        llm,
        PromptBuilder.fromResources(texts),
        ReplyRenderer(texts),
        texts,
        clock,
        dialogs = dialogs,
        expenses = flow,
    )

    private inner class FixtureCore(
        private val ambiguous: Boolean = false,
        private var archived: Boolean = false,
        private val categorized: Boolean = false,
        private val fullSplit: Boolean = false,
        private val archivedNamesake: Boolean = false,
    ) : SystemCore {
        val requests = mutableListOf<JsonObject>()
        val commits = mutableListOf<UUID>()
        private var monthlyPending = true

        @Suppress("CyclomaticComplexMethod") // Независимые фикстуры REST-ответов.
        override suspend fun request(
            method: String,
            path: String,
            body: JsonObject?,
            operationId: UUID?,
        ): RestReply {
            val request = requireNotNull(body)
            requests += request
            if (request.string("action") == "reopen" && operationId != null) archived = false
            val account = snapshot.obj("account").with("archived_at", "2026-07-12T10:00:00Z".takeIf { archived })
            val categories =
                if (categorized) {
                    json(
                        """{"rows":[{"id":11,"name":"Транспорт"}]}""",
                    ).getValue("rows")
                } else {
                    snapshot.getValue("categories")
                }
            val state = JsonObject(snapshot + mapOf("account" to account, "categories" to categories))
            val third = if (fullSplit) """,{"person":12,"kopecks":0}""" else ""
            val response =
                when {
                    request.string("action") == "delete_account" ->
                        if (request.boolean("preview")) json("""{"snapshot":$state,"entry_count":1}""") else json("""{"deleted":true}""")
                    request.string("action") == "monthly_status" -> json("""{"pending":$monthlyPending}""")
                    request.string("action") == "monthly_keep" -> {
                        monthlyPending = false
                        json("""{"kept":true}""")
                    }
                    request.string("action") == "archive_list" && archivedNamesake ->
                        json("""{"accounts":[{"id":9,"name":"Дача","archived_at":"2026-07-12T10:00:00Z"}]}""")
                    request.string("action") == "accounts" ->
                        if (ambiguous) {
                            json("""{"accounts":[{"id":8,"name":"Дача"},{"id":9,"name":"Дорога"}]}""")
                        } else {
                            json("""{"accounts":[{"id":8,"name":"Дача"}]}""")
                        }
                    request.boolean("preview") ->
                        json(
                            """{"snapshot":$state,"after":[{"kind":"purchase","date":"2026-07-12","description":"Пляж",
                       "payer":12,"total":100000,"shares":[{"person":10,"kopecks":50000},{"person":11,"kopecks":50000}$third]}]}""",
                        )
                    else -> state
                }
            if (operationId != null) commits += operationId
            return RestReply(200, response)
        }
    }
}

private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
