package theseus.agent.expense

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theseus.agent.core.CoreUser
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

class ExpenseReportsTest {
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
    fun `card dates use account time zone and omit only the current year`() {
        val midnight = Clock.fixed(Instant.parse("2026-12-31T22:00:00Z"), ZoneOffset.UTC)
        val render = ExpenseRender(Texts.load("expense/texts.properties"), midnight)
        val account = snapshot.obj("account")
        assertEquals("1 января, пятница", render.date("2027-01-01", account))
        assertEquals("31 декабря 2026, четверг", render.date("2026-12-31", account))
        assertEquals("1 августа 2023, вторник", render.date("2023-08-01", account))
        assertEquals("Дача · 1 января, пятница · открыт", render.accountLabel(account.with("created_at", midnight.instant().toString())))
    }

    @Test
    fun `summary shows a short date only for participants marked as joining for new expenses`() {
        val render = ExpenseRender(Texts.load("expense/texts.properties"), clock)
        val people = snapshot.rows("people")
        val updatedPeople = people.dropLast(1) + people.last().with("new_expenses_since", "2026-12-23")
        val withLateMember = JsonObject(snapshot + ("people" to JsonArray(updatedPeople)))
        assertEquals("Маша, Аня, Саша (с 23.12.26)", render.summary(withLateMember, "brief").last())
    }

    @Test
    fun `one message creates a single confirmation for the account and three purchases`() =
        runTest {
            val core = FixtureCore()
            val flow = flow(core, InMemoryAgentStore())
            val text =
                "создай новый счет - Командировка. едут Настя, Витя, Ира\n" +
                    "Настя заплатила за уборку - 2100\nВитя заплатил за пиво - 3200 \nИра заплатила за такси - 2005"
            val raw = """{"action":"create","name":"Командировка","names":["Настя","Витя","Ира"],"purchases":[
                {"payer":"Настя","description":"уборка","amount":"2100"},
                {"payer":"Витя","description":"пиво","amount":"3200"},
                {"payer":"Ира","description":"такси","amount":"2005"}]}"""
            val llm = FakeLlm(ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("1", EXPENSE_TOOL, raw))))
            val preview = requireNotNull(handler(llm, flow).handleReply(user.chatId, text, "trip"))
            assertTrue(preview.text.contains("7 305 ₽"), preview.text)
            assertTrue(core.commits.isEmpty())
            flow.sent(user.id, user.chatId, 703, preview.parts.single().operationKey)
            val accept =
                Incoming(
                    "accept",
                    user.chatId,
                    callback =
                        preview.buttons
                            .single()
                            .first()
                            .data,
                )
            flow.callback(accept, user)
            assertEquals(1, core.commits.size)
            val saved = core.requests.single { it.string("confirmed_at") != null }
            assertEquals(listOf(210000L, 320000L, 200500L), saved.rows("initial_purchases").map { it.number("kopecks") })
            val link = requireNotNull(flow.link(user, 703))
            assertEquals(8L, link.account)
            assertEquals(listOf(91L, 92L, 93L), link.entries.map { it.id })
        }

    @Test
    fun `create with purchases keeps all rows while asking for amount and unknown payer`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore()
            val flow = flow(core, store)
            val raw = """{"action":"create","name":"Командировка","names":["Настя","Витя"],"purchases":[
                {"payer":"Настя","description":"уборка","amount":"2100"},
                {"payer":"Витя","description":"пиво","amount":"3200"},
                {"payer":"Ира","description":"такси"}]}"""
            val question = flow.intent(user, "create", raw, null, now)
            assertEquals("Сколько за «такси»?", question.text)
            flow.sent(user.id, user.chatId, 701, question.parts.single().operationKey)
            val payer = requireNotNull(flow.continueAmount(user, "amount", "2005", flow.link(user, 701)))
            assertTrue(payer.text.contains("Ира"))
            flow.sent(user.id, user.chatId, 702, payer.parts.single().operationKey)
            val preview = requireNotNull(flow.continueDraft(user, "payer", "да", flow.link(user, 702)))
            assertTrue(preview.text.contains("Настя, Витя, Ира"), preview.text)
            assertTrue(preview.text.contains("7 305 ₽"), preview.text)
            assertTrue(preview.text.contains("Оплата: Ира"))
            assertEquals(2, preview.buttons.flatten().size)
            val rows = core.requests.single { it.boolean("preview") }.rows("initial_purchases")
            assertEquals(listOf(-1L, -2L, -3L), rows.map { it.number("payer") })
            assertTrue(rows.all { it["people"].toString() == "[-1,-2,-3]" })
            assertTrue(core.commits.isEmpty())
        }

    @Test
    fun `resolve inferred participants and split with new payer`() {
        val create =
            ExpenseIntent(
                "create",
                purchases =
                    listOf(
                        PurchaseIntent(payer = "я", amount = "500"),
                        PurchaseIntent(payer = "Аня", amount = "700"),
                    ),
            )
        val members = ExpenseParticipants(create, user.name)
        assertEquals(listOf("Маша", "Аня"), members.names)
        assertEquals(0, members.owner)
        val add =
            ExpenseIntent(
                "add_person",
                names = listOf("Олег"),
                purchases =
                    listOf(
                        PurchaseIntent(payer = "Олег", date = "yesterday", amount = "2000", people = listOf("я", "Олег")),
                    ),
            )
        val batch = InitialPurchases(add, ExpenseParticipants(add, user.name), snapshot, now)
        val row = batch.purchases("Расход").single().jsonObject
        assertEquals("2026-07-11", row.string("date"))
        assertEquals(-1L, row.number("payer"))
        assertEquals("[10,-1]", row["people"].toString())
    }

    @Test
    fun `balance requires choosing which expenses to count before confirming participants`() =
        runTest {
            for (retroactive in listOf(false, true)) {
                val store = InMemoryAgentStore()
                val core = FixtureCore(balance = 35_000)
                val raw = """{"action":"add_person","names":["Лена"]}"""
                val question = flow(core, store).intent(user, "join", raw, null, now)
                val choices = question.buttons.flatten()
                assertEquals(listOf("Только новые", "С начала счёта"), choices.map { it.text })
                assertTrue(question.text.contains("В счёте остались долги"))
                assertTrue(core.commits.isEmpty())
                val restarted = flow(core, store)
                val preview =
                    if (retroactive) {
                        store.beginEvent(EventSnapshot(Incoming("join", user.chatId), user, null))
                        store.finishWithParts("join", question)
                        store.delivered("join")
                        val dialogs = FakeDialogs()
                        val session = dialogs.open(user.id, user.chatId, now)
                        dialogs.append(session.id, user.id, "join", Role.ASSISTANT, question.text, now)
                        val llm = FakeLlm()
                        requireNotNull(handler(llm, restarted, dialogs).handleReply(user.chatId, "с начала счета", "policy")).also {
                            assertTrue(llm.requests.isEmpty())
                        }
                    } else {
                        restarted.callback(Incoming("policy", user.chatId, callback = choices.first().data), user)
                    }
                assertTrue(core.commits.isEmpty())
                val accept = preview.buttons.flatten().single { it.text == "Сохранить" }
                assertEquals(retroactive.toString(), core.requests.single { it.boolean("preview") }["include_previous_expenses"].toString())
                assertEquals(retroactive, preview.text.contains("Пересчитаю доли"))
                restarted.callback(Incoming("ok", user.chatId, callback = accept.data), user)
                val saved = core.requests.single { it.string("confirmed_at") != null }
                assertEquals(retroactive.toString(), saved["include_previous_expenses"].toString())
                assertEquals(2L, saved.number("version"))
                assertEquals(1, core.commits.size)
            }
        }

    @Test
    fun `settled account with purchases does not ask how to count old expenses`() =
        runTest {
            val core = FixtureCore()
            val flow = flow(core, InMemoryAgentStore())
            val raw = """{"action":"add_person","names":["Лена"]}"""
            val card = flow.intent(user, "join", raw, null, now)
            val accept = card.buttons.flatten().single { it.text == "Сохранить" }
            assertTrue(core.commits.isEmpty())
            flow.callback(Incoming("ok", user.chatId, callback = accept.data), user)
            val saved = core.requests.single { it.string("confirmed_at") != null }
            assertFalse(saved.boolean("include_previous_expenses"))
        }

    @Test
    fun `both preview and receipt edit the same saved purchase after restart`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore()
            val flow = flow(core, store)
            val raw = """{"action":"purchase","purchases":[{"description":"Пляж","amount":"1440","payer":"Саша"}]}"""
            val preview = flow.intent(user, "p", raw, null, now)
            flow.sent(user.id, user.chatId, 501, preview.parts.single().operationKey)
            assertTrue(flow.link(user, 501)!!.entries.isEmpty())
            val saved =
                flow.callback(
                    Incoming(
                        "ok",
                        user.chatId,
                        callback =
                            preview.buttons
                                .single()
                                .first()
                                .data,
                    ),
                    user,
                )
            flow.sent(user.id, user.chatId, 502, saved.parts.single().operationKey)
            val restarted = flow(core, store)
            val llm = FakeLlm()
            val pipeline = handler(llm, restarted)
            for (id in listOf(501L, 502L)) {
                assertEquals(listOf(EntryLink("purchase", 91)), restarted.link(user, id)?.entries)
                val result = requireNotNull(pipeline.handleReply(user.chatId, "измени: не 1440, а 1660", "edit$id", id))
                assertTrue(result.buttons.isNotEmpty(), result.text)
                val edit = core.requests.last { it.boolean("preview") }
                assertEquals("edit_purchase", edit.string("action"))
                assertEquals(91L, edit.number("entry"))
                val row = edit.rows("purchases").single()
                assertEquals(166000L, row.number("kopecks"))
                assertEquals(12L, row.number("payer"))
                assertEquals("[10,11]", row["people"].toString())
                assertEquals(7L, row.number("category"))
            }
            val stale = requireNotNull(pipeline.handleReply(user.chatId, "не 1300, а 1600", "old", 501))
            assertTrue(stale.buttons.isEmpty())
            assertTrue(stale.text.contains("Сумма уже изменилась"))
            assertTrue(llm.requests.isEmpty())
            assertEquals(1, core.commits.size)
        }

    @Test
    fun `date and person reports show payments only and settlement is separate`() =
        runTest {
            val core = FixtureCore()
            val flow = flow(core, InMemoryAgentStore())
            val main = flow.intent(user, "view", """{"action":"view"}""", null, now)

            suspend fun click(
                reply: theseus.agent.system.BotReply,
                label: String,
            ) = flow.callback(
                Incoming(
                    "click-$label",
                    user.chatId,
                    callback =
                        reply.buttons
                            .flatten()
                            .single { it.text == label }
                            .data,
                ),
                user,
            )
            assertEquals(
                listOf("По участникам", "По датам", "Финальный подсчёт", "Все операции", "В архив", "Удалить счёт"),
                main.buttons.map { it.single().text },
            )
            val person = click(main, "По участникам")
            val dates = click(main, "По датам")
            val final = click(main, "Финальный подсчёт")
            assertTrue(person.text.contains("Саша · 0 ₽\nОплачено: 700 ₽\nДоля расходов: 100 ₽"), person.text)
            assertTrue(person.text.contains("1. Пляж\n10 июля, пятница · Оплачено: 700 ₽"), person.text)
            assertTrue(person.text.contains("1. Пляж\n10 июля, пятница · Доля: 350 ₽"), person.text)
            assertTrue(requireNotNull(person.parts.single().html).contains("<blockquote expandable>"))
            assertTrue(dates.text.startsWith("Дача / По датам\n\nОбщие расходы: 1 000 ₽"))
            assertTrue(dates.text.contains("10 июля, пятница · 700 ₽\n\n1. Пляж — 700 ₽\nОплата: Саша"), dates.text)
            assertTrue(dates.text.contains("11 июля, суббота · 300 ₽\n\n2. Еда — 300 ₽\nОплата: Маша"), dates.text)
            val datesHtml = requireNotNull(dates.parts.single().html)
            assertTrue(datesHtml.contains("<blockquote expandable><i>10 июля, пятница</i> · <b>700 ₽</b>\n\n1. Пляж"))
            assertTrue(datesHtml.contains("<blockquote expandable><i>11 июля, суббота</i> · <b>300 ₽</b>\n\n2. Еда"))
            flow.sent(user.id, user.chatId, 504, dates.parts.single().operationKey)
            assertEquals(listOf(1, 2), flow.link(user, 504)?.entries?.map { it.number })
            assertFalse(main.text.contains("→"))
            assertTrue(final.text.contains("Маша → Саша\n350 ₽"))
            assertTrue(final.text.contains("1 перевод на общую сумму 350 ₽."))
            assertTrue(listOf(dates, final).all { it.buttons.isEmpty() })
            assertEquals(main.text, click(person, "‹ К счёту").text)
            flow.sent(user.id, user.chatId, 503, person.parts.single().operationKey)
            val args = """{"action":"edit_purchase","number":1,"purchases":[{"amount":"1243"}]}"""
            val llm = FakeLlm(ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("1", EXPENSE_TOOL, args))))
            val edit = requireNotNull(handler(llm, flow).handleReply(user.chatId, "исправь - за пляж было 1243", "edit-report", 503))
            assertTrue(edit.buttons.isNotEmpty(), edit.text)
            assertTrue(
                llm.requests
                    .single()
                    .messages
                    .any { it.content.orEmpty().contains("Пляж") },
            )
            val preview = core.requests.single { it.boolean("preview") }
            assertEquals(1L, preview.number("entry"))
            assertEquals(124300L, preview.rows("purchases").single().number("kopecks"))
            assertTrue(core.commits.isEmpty())
        }

    @Test
    fun `long reports preserve reply numbers across pages and reject stale navigation`() =
        runTest {
            val core = FixtureCore(expandedReport = true)
            val flow = flow(core, InMemoryAgentStore())
            val first = flow.intent(user, "dates", """{"action":"view","view":"date"}""", null, now)
            val next = first.buttons.single().single()
            assertEquals("Дальше", next.text)
            assertTrue(next.data.toByteArray().size <= 64)
            val second = flow.callback(Incoming("dates-2", user.chatId, callback = next.data), user)
            val shown = Regex("""(?m)^(\d+)\. (Запись \d+)""").find(second.text)!!
            val number = shown.groupValues[1].toInt()
            assertTrue(number > 1)
            flow.sent(user.id, user.chatId, 512, second.parts.single().operationKey)
            val link = requireNotNull(flow.link(user, 512))
            val linkedEntry = link.entry(number)
            assertEquals(shown.groupValues[2], linkedEntry?.description?.substringBefore(" —"))
            assertEquals(null, link.entry(1))
            assertTrue(first.text.length <= 4000 && second.text.length <= 4000)

            core.version++
            val refreshed = flow.callback(Incoming("dates-changed", user.chatId, callback = next.data), user)
            assertTrue(refreshed.text.startsWith("Счёт или карточка изменились"), refreshed.text)
            assertTrue(refreshed.buttons.flatten().any { it.text == "По датам" })
        }

    @Test
    fun `retry extracts a partial purchase and preserves the split across restart`() =
        runTest {
            val core = FixtureCore()
            val store = InMemoryAgentStore()
            val dialogs = FakeDialogs()
            val args = """{"action":"purchase","purchases":[{"description":"пиво","payer":"Аня","people":["я","Аня"]}]}"""
            val llm =
                FakeLlm(
                    ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("1", "assistant_reply", """{"topic":"clarify_expense"}"""))),
                    ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("2", EXPENSE_TOOL, args))),
                )
            val first = handler(llm, flow(core, store), dialogs)
            val question = requireNotNull(first.handleReply(user.chatId, "Аня платила за пиво, только я и она", "partial"))
            assertEquals("Сколько за «пиво»?", question.text)
            assertTrue(core.requests.none { it.boolean("preview") })
            store.beginEvent(EventSnapshot(Incoming("partial", user.chatId), user, null))
            store.finishWithParts("partial", question)
            store.delivered("partial")
            val restarted = handler(llm, flow(core, store), dialogs)
            val card = requireNotNull(restarted.handleReply(user.chatId, "1 250,50 ₽", "amount"))
            assertTrue(card.buttons.isNotEmpty(), card.text)
            val row =
                core.requests
                    .single { it.boolean("preview") }
                    .rows("purchases")
                    .single()
            assertEquals(125050L, row.number("kopecks"))
            assertEquals(11L, row.number("payer"))
            assertEquals("[10,11]", row["people"].toString())
            assertEquals(2, llm.requests.size)
            assertTrue(core.commits.isEmpty())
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
        reminderCore: FakeCore = FakeCore(mapOf(user.chatId to user)),
    ) = MessageHandler(
        reminderCore,
        llm,
        PromptBuilder.fromResources(texts),
        ReplyRenderer(texts),
        texts,
        clock,
        dialogs = dialogs,
        expenses = flow,
    )

    private inner class FixtureCore(
        private val balance: Long = 0,
        private val expandedReport: Boolean = false,
    ) : SystemCore {
        var version = 2L
        val requests = mutableListOf<JsonObject>()
        val commits = mutableListOf<UUID>()

        @Suppress("LongMethod") // Независимые фикстуры ответов core.
        override suspend fun request(
            method: String,
            path: String,
            body: JsonObject?,
            operationId: UUID?,
        ): RestReply {
            val request = requireNotNull(body)
            requests += request
            val state =
                JsonObject(
                    snapshot +
                        ("account" to JsonObject(snapshot.obj("account") + ("version" to JsonPrimitive(version)))) +
                        json(
                            """{"balances":[{"person":10,"balance":$balance,"paid":30000,"share":45000},
                                {"person":11,"balance":0,"paid":0,"share":45000},
                                {"person":12,"balance":${-balance},"paid":70000,"share":10000}]}""",
                        ),
                )
            if (operationId != null) {
                commits += operationId
                val receipt =
                    when (request.string("action")) {
                        "create" -> JsonObject(state + json("""{"applied":[91,92,93]}"""))
                        "purchase" -> JsonObject(state + json("""{"applied":[91]}"""))
                        "add_person" -> state
                        else -> error("Неожиданная запись")
                    }
                return RestReply(200, receipt)
            }
            val response =
                when {
                    request.string("action") == "create" -> {
                        check(request.boolean("preview"))
                        json(
                            """{"snapshot":{"account":{"name":"Командировка"},"people":[
                            {"id":-1,"name":"Настя","active":true},{"id":-2,"name":"Витя","active":true},{"id":-3,"name":"Ира","active":true}]},
                            "batch_total":730500,"after":[
                            {"kind":"purchase","description":"уборка","payer":-1,"total":210000},
                            {"kind":"purchase","description":"пиво","payer":-2,"total":320000},
                            {"kind":"purchase","description":"такси","payer":-3,"total":200500}]}""",
                        )
                    }
                    request.string("action") == "purchase_entry" ->
                        json(
                            """{"id":91,"kind":"purchase","date":"2026-07-12","description":"Пляж","payer":12,"total":144000,
                        "kopecks":144000,"category":7,"shares":[{"person":10},{"person":11}]}""",
                        )
                    request.string("action") == "report" -> JsonObject(state + ("purchases" to reportPurchases()))
                    request.string("action") == "snapshot" ->
                        JsonObject(
                            state + json("""{"transfers":[{"from":10,"to":12,"kopecks":35000}]}"""),
                        )
                    request.string("action") == "dialog_context" -> json("""{"accounts":[{"name":"Дача"}]}""")
                    request.string("action") == "accounts" -> json("""{"accounts":[{"id":8,"name":"Дача"}]}""")
                    request.boolean("preview") -> json("""{"snapshot":$state,"after":[]}""")
                    else -> error("Неожиданный вызов")
                }
            return RestReply(200, response)
        }

        private fun reportPurchases(): JsonArray {
            val rows =
                json(
                    """{"purchases":[
                        {"id":2,"date":"2026-07-11","description":"Еда","payer":10,"total":30000,
                         "shares":[{"person":10,"kopecks":10000},{"person":11,"kopecks":10000},{"person":12,"kopecks":10000}]},
                        {"id":1,"date":"2026-07-10","description":"Пляж","payer":12,"total":70000,
                         "shares":[{"person":10,"kopecks":35000},{"person":11,"kopecks":35000}]}
                        ]}""",
                ).rows("purchases")
            return if (expandedReport) {
                JsonArray(
                    List(25) { index ->
                        val row = rows.first().with("description", "Запись $index — " + "длинное название ".repeat(30))
                        JsonObject(row + ("id" to JsonPrimitive(index + 1)))
                    },
                )
            } else {
                JsonArray(rows)
            }
        }
    }
}

private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
