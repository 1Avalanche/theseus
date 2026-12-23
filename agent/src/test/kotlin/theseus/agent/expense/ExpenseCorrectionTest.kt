package theseus.agent.expense

import dev.inmo.tgbotapi.bot.TelegramBot
import dev.inmo.tgbotapi.requests.send.SendTextMessage
import dev.inmo.tgbotapi.types.MessageId
import dev.inmo.tgbotapi.types.message.HTMLParseMode
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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
import theseus.agent.system.BotReply
import theseus.agent.system.EventSnapshot
import theseus.agent.system.InMemoryAgentStore
import theseus.agent.system.Incoming
import theseus.agent.system.RestReply
import theseus.agent.system.SystemCore
import theseus.agent.system.finishWithParts
import theseus.agent.telegram.TelegramBotRunner
import theseus.agent.texts.Texts
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class ExpenseCorrectionTest {
    @Test
    fun `numbered amount correction uses the delivered journal with or without a quote`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore(savedPurchaseAmount = 320_000)
            val flow = flow(core, store)
            val summary = flow.intent(user, "summary", """{"action":"view"}""", null, now)
            val button = summary.buttons.flatten().single { it.text == "Все операции" }
            val journal = flow.callback(Incoming("journal", user.chatId, callback = button.data), user)
            deliver(flow, store, "journal", journal, 501)
            val dialogs =
                FakeDialogs().apply {
                    session = session.copy(entries = listOf(DialogEntry(1, Role.ASSISTANT, journal.text, "journal")))
                }
            val llm = FakeLlm()
            val reminderCore = FakeCore(mapOf(user.chatId to user))
            val handler = handler(llm, flow(core, store), dialogs, reminderCore)
            val text = "измени 1 операцию - должно быть не 3200, а 3400"
            for ((index, quote) in listOf(null, 501L).withIndex()) {
                val reply = requireNotNull(handler.handleReply(user.chatId, text, "edit-$index", quote))
                assertTrue(reply.buttons.isNotEmpty(), reply.text)
            }
            val previews = core.requests.filter { it.string("action") == "edit_purchase" && it.boolean("preview") }
            assertEquals(listOf(71L, 71L), previews.map { it.number("entry") })
            assertEquals(listOf(340_000L, 340_000L), previews.map { it.rows("purchases").single().number("kopecks") })
            assertTrue(reminderCore.calls.isEmpty())
            assertTrue(llm.requests.isEmpty())
            assertTrue(core.commits.isEmpty())

            val unknown = requireNotNull(handler.handleReply(user.chatId, text.replace("1 операцию", "3 операцию"), "unknown", 501))
            assertTrue(unknown.text.contains("Какую операцию"))
            assertTrue(unknown.buttons.isEmpty())
            assertEquals(2, core.requests.count { it.boolean("preview") })
        }

    @Test
    fun `account name from the model keeps the delivered journal row binding`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore()
            val flow = flow(core, store)
            val journal = flow.intent(user, "journal", """{"action":"journal"}""", null, now)
            deliver(flow, store, "journal", journal, 501)
            val dialogs =
                FakeDialogs().apply {
                    session = session.copy(entries = listOf(DialogEntry(1, Role.ASSISTANT, journal.text, "journal")))
                }
            val call =
                ToolCall(
                    "edit",
                    EXPENSE_TOOL,
                    """{"action":"edit_purchase","account":"Дача","number":1,"purchases":[{"description":"коттедж"}]}""",
                )
            val llm = FakeLlm(ChatMessage(Role.ASSISTANT, null, listOf(call)))
            val edited =
                requireNotNull(
                    handler(llm, flow, dialogs).handleReply(user.chatId, "переименуй первую операцию в коттедж", "edit"),
                )
            assertTrue(edited.buttons.isNotEmpty(), edited.text)
            val preview = core.requests.single { it.boolean("preview") }
            assertEquals(71L, preview.number("entry"))
            assertEquals("коттедж", preview.rows("purchases").single().string("description"))
            assertTrue(core.commits.isEmpty())
        }

    @Test
    fun `reply to saved purchase or its confirmed card changes the total in rubles`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore(savedPurchaseAmount = 120_550)
            val flow = flow(core, store)
            val raw = """{"action":"purchase","purchases":[{"description":"домик","payer":"Саша","amount":"1205,50"}]}"""
            val card = flow.intent(user, "card", raw, null, now)
            deliver(flow, store, "card", card, 501)
            val saved =
                flow.callback(
                    Incoming(
                        "save",
                        user.chatId,
                        callback =
                            card.buttons
                                .single()
                                .first()
                                .data,
                    ),
                    user,
                )
            deliver(flow, store, "save", saved, 502)
            val llm = FakeLlm()
            val reminderCore = FakeCore(mapOf(user.chatId to user))
            val restarted = handler(llm, flow(core, store), reminderCore = reminderCore)
            for (quote in listOf(501L, 502L)) {
                val reply =
                    requireNotNull(
                        restarted.handleReply(user.chatId, "измени: сумма должна быть 1305,5", "edit-$quote", quote),
                    )
                assertTrue(reply.buttons.isNotEmpty(), reply.text)
                assertTrue(reply.text.contains("1 305,50 ₽"), reply.text)
            }
            val previews = core.requests.filter { it.string("action") == "edit_purchase" && it.boolean("preview") }
            assertEquals(listOf(71L, 71L), previews.map { it.number("entry") })
            previews.forEach {
                val purchase = it.rows("purchases").single()
                assertEquals(130_550L, purchase.number("kopecks"))
                assertEquals("домик", purchase.string("description"))
                assertEquals(12L, purchase.number("payer"))
                assertEquals("[10,11]", purchase["people"].toString())
            }
            assertTrue(reminderCore.calls.isEmpty())
            assertTrue(llm.requests.isEmpty())
            assertEquals(1, core.commits.size)
        }

    @Test
    fun `reply with the new amount before the old amount edits the quoted purchase`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore(savedPurchaseAmount = 120_000, description = "пляж")
            val flow = flow(core, store)
            val raw = """{"action":"purchase","purchases":[{"description":"пляж","payer":"Саша","amount":"1200"}]}"""
            val card = flow.intent(user, "beach", raw, null, now)
            deliver(flow, store, "beach", card, 501)
            val save = card.buttons.flatten().single { it.text == "Сохранить" }
            val saved = flow.callback(Incoming("save-beach", user.chatId, callback = save.data), user)
            deliver(flow, store, "save-beach", saved, 502)
            val llm = FakeLlm()
            val reminderCore = FakeCore(mapOf(user.chatId to user))
            val restarted = flow(core, store)
            val handler = handler(llm, restarted, reminderCore = reminderCore)

            val turns =
                listOf(
                    501L to "измени: должно быть 1300, не 1200",
                    502L to "измени: должно быть 1300, не 1200",
                    501L to "должно быть 1300, а не 1200",
                    502L to "измени на 1300",
                )
            val buttons =
                turns.mapIndexed { index, (quote, text) ->
                    val reply = requireNotNull(handler.handleReply(user.chatId, text, "edit-$index", quote))
                    assertTrue(reply.text.contains("Сумма: 1 200 ₽ → 1 300 ₽"), reply.text)
                    reply.buttons.flatten().single { it.text == "Сохранить" }
                }
            val stale =
                requireNotNull(handler.handleReply(user.chatId, "измени: должно быть 1300, не 1100", "stale", 501))
            assertTrue(stale.text.contains("Сумма уже изменилась"), stale.text)
            assertTrue(stale.buttons.isEmpty())

            val previews = core.requests.filter { it.string("action") == "edit_purchase" && it.boolean("preview") }
            assertEquals(List(turns.size) { 71L }, previews.map { it.number("entry") })
            assertEquals(List(turns.size) { 130_000L }, previews.map { it.rows("purchases").single().number("kopecks") })
            assertTrue(previews.all { it.rows("purchases").single().string("description") == "пляж" })
            assertEquals(1, core.commits.size)
            val receipt = restarted.callback(Incoming("save-edit", user.chatId, callback = buttons.first().data), user)
            assertEquals("Сохранено", receipt.text)
            val applied = core.requests.single { it.string("action") == "edit_purchase" && it.string("confirmed_at") != null }
            assertEquals(71L, applied.number("entry"))
            assertEquals(130_000L, applied.rows("purchases").single().number("kopecks"))
            assertTrue(reminderCore.calls.isEmpty())
            assertTrue(llm.requests.isEmpty())
        }

    @Test
    fun `incomplete expenses ask about the missing field`() =
        runTest {
            val core = FixtureCore()
            val flow = flow(core, InMemoryAgentStore())
            val cases =
                mapOf(
                    """{"action":"purchase","purchases":[{"amount":"700","payer":"Саша"}]}""" to "За что заплатили?",
                    """{"action":"purchase","purchases":[{"description":"такси","amount":"700"}]}""" to "Кто заплатил за «такси»?",
                    """{"action":"purchase","purchases":[{"description":"такси","payer":"Саша"}]}""" to "Сколько за «такси»?",
                    """{"action":"repayment","repayment":{"to":"Саша","amount":"700"}}""" to "Кто вернул деньги?",
                    """{"action":"repayment","repayment":{"from":"Маша","amount":"700"}}""" to "Кому вернули деньги?",
                    """{"action":"repayment","repayment":{"from":"Маша","to":"Саша"}}""" to "Сколько вернули?",
                )
            for ((index, case) in cases.entries.withIndex()) {
                val reply = flow.intent(user, "incomplete-$index", case.key, null, now)
                assertEquals(case.value, reply.text)
                assertTrue(reply.buttons.isEmpty())
            }
            assertTrue(core.requests.none { it.boolean("preview") })
        }

    @Test
    fun `description completes the delivered purchase draft with or without a quote`() =
        runTest {
            for (quote in listOf(null, 501L)) {
                val store = InMemoryAgentStore()
                val core = FixtureCore(accountName = "Сочи")
                val flow = flow(core, store)
                val dialogs = FakeDialogs()
                val llm =
                    FakeLlm(
                        ChatMessage(
                            Role.ASSISTANT,
                            null,
                            listOf(
                                ToolCall(
                                    "purchase",
                                    EXPENSE_TOOL,
                                    """{"action":"purchase","account":"Сочи","purchases":[{"amount":"3000","payer":"Саша"}]}""",
                                ),
                            ),
                        ),
                        ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("ask", "assistant_reply", """{"topic":"clarify_expense"}"""))),
                    )

                val draft = requireNotNull(handler(llm, flow, dialogs).handleReply(user.chatId, "Сочи - Саша оплатил 3000", "draft"))
                assertEquals("За что заплатили?", draft.text)
                deliver(flow, store, "draft", draft, 501)

                val restarted = flow(core, store)
                val reply = requireNotNull(handler(llm, restarted, dialogs).handleReply(user.chatId, "За ресторан", "description", quote))
                assertEquals(listOf("Сохранить", "Отмена"), reply.buttons.flatten().map { it.text }, reply.text)
                val preview = core.requests.single { it.boolean("preview") }
                assertEquals(8L, preview.number("account"))
                val purchase = preview.rows("purchases").single()
                assertEquals("ресторан", purchase.string("description"))
                assertEquals(300_000L, purchase.number("kopecks"))
                assertEquals(12L, purchase.number("payer"))
                assertEquals("2026-07-12", purchase.string("date"))
                assertEquals(1, llm.requests.size)
                assertTrue(core.commits.isEmpty())

                val save = reply.buttons.flatten().single { it.text == "Сохранить" }
                val saved = restarted.callback(Incoming("save", user.chatId, callback = save.data), user)
                assertEquals("Сохранено", saved.text)
                assertEquals(1, core.commits.size)
            }
        }

    @Test
    fun `description continuation ignores a new expense and an expired draft`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore()
            val flow = flow(core, store)
            val raw = """{"action":"purchase","purchases":[{"amount":"3000","payer":"Саша"}]}"""
            val draft = flow.intent(user, "draft", raw, null, now)
            deliver(flow, store, "draft", draft, 501)
            val link = requireNotNull(flow.link(user, 501))

            assertNull(flow.continueDraft(user, "new", "За такси Саша заплатил 500", link))
            val later = flow(core, store, Clock.offset(clock, Duration.ofHours(1)))
            assertNull(later.continueDraft(user, "late", "За ресторан", link))
            assertTrue(core.requests.none { it.boolean("preview") })
            assertTrue(core.commits.isEmpty())
        }

    @Test
    fun `amount alone completes a repayment draft`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore()
            val flow = flow(core, store)
            val raw = """{"action":"repayment","repayment":{"from":"Маша","to":"Саша"}}"""
            val draft = flow.intent(user, "draft", raw, null, now)
            deliver(flow, store, "draft", draft, 501)
            val dialogs =
                FakeDialogs().apply {
                    session = session.copy(entries = listOf(DialogEntry(1, Role.ASSISTANT, draft.text, "draft")))
                }
            val llm = FakeLlm()
            val reply = requireNotNull(handler(llm, flow, dialogs).handleReply(user.chatId, "700", "amount"))
            assertTrue(reply.buttons.isNotEmpty(), reply.text)
            val repayment = core.requests.single { it.boolean("preview") }.obj("repayment")
            assertEquals(70_000L, repayment.number("kopecks"))
            assertEquals(10L, repayment.number("from"))
            assertEquals(12L, repayment.number("to"))
            assertTrue(llm.requests.isEmpty())
            assertTrue(core.commits.isEmpty())
        }

    private suspend fun deliver(
        flow: ExpenseFlow,
        store: InMemoryAgentStore,
        event: String,
        reply: BotReply,
        message: Long,
    ) {
        store.beginEvent(EventSnapshot(Incoming(event, user.chatId), user, null))
        store.finishWithParts(event, reply)
        val bot = mockk<TelegramBot>()
        val request = slot<SendTextMessage>()
        coEvery { bot.execute(capture(request)) } returns mockk { every { messageId } returns MessageId(message) }
        val runner = TelegramBotRunner(bot, mockk(), mockk(), store, mockk(), 1, expenses = flow)
        runner.send(user.chatId, requireNotNull(store.findEvent(event)?.reply).copy(parts = emptyList()), event)
        val html = reply.parts.single().html
        assertEquals((html ?: reply.text) + "\n\u200B", request.captured.text)
        assertEquals(html?.let { HTMLParseMode }, request.captured.parseMode)
        store.delivered(event)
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

    private class FixtureCore(
        private val savedPurchaseAmount: Long = 120_550,
        description: String = "домик",
        accountName: String = "Дача",
    ) : SystemCore {
        val requests = mutableListOf<JsonObject>()
        val commits = mutableListOf<UUID>()
        private val account =
            json("""{"id":8,"name":"$accountName","timezone":"Europe/Moscow","version":2,"owner_participant":10}""")
        private val dialogContext = json("""{"accounts":[{"name":"$accountName"}]}""")
        private val people =
            """[{"id":10,"name":"Маша","active":true},{"id":11,"name":"Аня","active":true},{"id":12,"name":"Саша","active":true}]"""
        private val state =
            json("""{"account":$account,"people":$people,"total":$savedPurchaseAmount,"count":1,"balances":[],"transfers":[]}""")
        private val saved =
            json(
                """{"id":71,"kind":"purchase","date":"2026-07-12","description":"$description","payer":12,"total":$savedPurchaseAmount,
                    "kopecks":$savedPurchaseAmount,"shares":[{"person":10,"kopecks":0},{"person":11,"kopecks":0}]}""",
            )

        override suspend fun request(
            method: String,
            path: String,
            body: JsonObject?,
            operationId: UUID?,
        ): RestReply {
            val request = requireNotNull(body)
            requests += request
            if (operationId != null) commits += operationId
            val response =
                when {
                    request.boolean("preview") -> preview(request)
                    request.string("action") == "accounts" -> json("""{"accounts":[$account]}""")
                    request.string("action") == "dialog_context" -> dialogContext
                    request.string("action") == "snapshot" -> state
                    request.string("action") == "purchase_entry" -> saved
                    request.string("action") == "journal" -> {
                        val second = JsonObject(saved.with("description", "еда") + json("""{"id":72}"""))
                        json("""{"account":$account,"people":$people,"total":$savedPurchaseAmount,"entries":[$saved,$second]}""")
                    }
                    request.string("action") == "purchase" && operationId != null ->
                        JsonObject(state + json("""{"applied":[71]}"""))
                    request.string("action") == "edit_purchase" && operationId != null -> state
                    else -> error("Неожиданный запрос расходов")
                }
            return RestReply(200, response)
        }

        private fun preview(request: JsonObject): JsonObject {
            val after =
                request.rows("purchases").singleOrNull()?.let { purchase ->
                    JsonObject(saved + purchase + ("total" to purchase.getValue("kopecks")))
                } ?: JsonObject(request.obj("repayment") + json("""{"kind":"repayment"}"""))
            return buildJsonObject {
                put("snapshot", state)
                if (request.string("action") == "edit_purchase") put("before", saved)
                put("after", json("""{"rows":[$after]}""").getValue("rows"))
            }
        }
    }

    private val user = CoreUser(7, 42, "active", "Маша", "female", "Europe/Moscow")
    private val now = Instant.parse("2026-07-12T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val texts = Texts.load("texts/agent.properties")
}

private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
