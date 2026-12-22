package theseus.agent.expense

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theseus.agent.core.CoreUser
import theseus.agent.core.ToolResult
import theseus.agent.dialog.DialogStore
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall
import theseus.agent.pipeline.FakeDialogs
import theseus.agent.pipeline.MessageHandler
import theseus.agent.pipeline.MessageHandlerTest.FakeCore
import theseus.agent.pipeline.MessageHandlerTest.FakeLlm
import theseus.agent.pipeline.ReminderActions
import theseus.agent.pipeline.ReplyRenderer
import theseus.agent.prompt.PromptBuilder
import theseus.agent.system.BotReply
import theseus.agent.system.EventSnapshot
import theseus.agent.system.InMemoryAgentStore
import theseus.agent.system.Incoming
import theseus.agent.system.McpOperations
import theseus.agent.system.ReminderReplyLinks
import theseus.agent.system.RestReply
import theseus.agent.system.SystemCore
import theseus.agent.system.finishWithParts
import theseus.agent.texts.Texts
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class ExpenseConversationTest {
    @Test
    fun `reply to an old account list cannot pick a new namesake`() =
        runTest {
            val store = InMemoryAgentStore()
            val calls = mutableListOf<JsonObject>()
            var current = 8L
            val core =
                SystemCore { _, _, body, _ ->
                    val request = requireNotNull(body)
                    calls += request
                    when (request.string("action")) {
                        "accounts" -> RestReply(200, json("""{"accounts":[{"id":$current,"name":"Дача"}]}"""))
                        "snapshot" ->
                            if (request.number("account") == current) {
                                RestReply(200, json("""{"account":{"id":$current,"name":"Дача","version":0}}"""))
                            } else {
                                RestReply(404, json("""{"error":{"code":"not_found"}}"""))
                            }
                        "delete_account" ->
                            RestReply(
                                200,
                                json("""{"snapshot":{"account":{"id":$current,"name":"Дача"}},"entry_count":0}"""),
                            )
                        else -> RestReply(200, json("""{"accounts":[]}"""))
                    }
                }
            val flow = ExpenseFlow(core, store, clock)
            val menu = flow.menu(user, "old")
            flow.sent(user.id, user.chatId, 501, menu.parts.single().operationKey)
            current = 99
            val llm = FakeLlm()
            val reply =
                requireNotNull(
                    handler(llm, ExpenseFlow(core, store, clock))
                        .handleReply(user.chatId, "удали счет Дача", "delete", 501),
                )
            assertTrue(reply.text.contains("Список счетов устарел"), reply.text)
            assertTrue(reply.buttons.isEmpty())
            assertTrue(calls.none { it.boolean("preview") || it.number("account") == 99L })
            assertTrue(llm.requests.isEmpty())
        }

    @Test
    fun `archive qualifier cannot fall back to an active namesake`() =
        runTest {
            val core = FixtureCore()
            val llm = FakeLlm()
            val reply =
                requireNotNull(
                    handler(llm, flow(core, InMemoryAgentStore()))
                        .handleReply(user.chatId, "удали архивный счет Дача", "delete"),
                )
            assertTrue(reply.buttons.isEmpty())
            assertTrue(core.requests.none { it.boolean("preview") })
            assertTrue(llm.requests.isEmpty())
        }

    @Test
    fun `archive qualifier selects the archived account when both names match`() =
        runTest {
            val core = FixtureCore(archivedName = "Дача")
            val llm = FakeLlm()
            val reply =
                requireNotNull(
                    handler(llm, flow(core, InMemoryAgentStore()))
                        .handleReply(user.chatId, "удали архивный счет Дача", "delete"),
                )
            assertTrue(reply.text.contains("№9"))
            assertEquals(9L, core.requests.single { it.boolean("preview") }.number("account"))
            assertTrue(core.commits.isEmpty())
            assertTrue(llm.requests.isEmpty())
        }

    @Test
    fun `unbound reply asks to choose a named account before any preview`() =
        runTest {
            val core = FixtureCore()
            val llm = FakeLlm()
            val flow = flow(core, InMemoryAgentStore())
            val handler = handler(llm, flow)
            val reply = requireNotNull(handler.handleReply(user.chatId, "удали счет Дача", "delete", 999))
            val choice = reply.buttons.single().single()
            assertTrue(choice.text.contains("Дача"))
            assertTrue(core.requests.none { it.boolean("preview") })
            val preview = flow.callback(Incoming("choose", user.chatId, callback = choice.data), user)
            assertEquals(2, preview.buttons.single().size)
            assertEquals(8L, core.requests.single { it.boolean("preview") }.number("account"))
            assertTrue(core.commits.isEmpty())
            assertTrue(llm.requests.isEmpty())
        }

    @Test
    fun `recent expense context blocks hallucinated reminder calls`() =
        runTest {
            for ((text, call) in listOf(
                "удали все покупки" to ToolCall("delete", "delete_reminder", """{"scope":"all"}"""),
                "а что с дачей" to ToolCall("list", "list_reminders", "{}"),
                "а что с дачей" to ToolCall("find", "find_reminders", """{"query":"Дача"}"""),
            )) {
                val store = InMemoryAgentStore()
                val flow = flow(FixtureCore(), store)
                val llm = FakeLlm(ChatMessage(Role.ASSISTANT, null, listOf(call)))
                val reminders = FakeCore(mapOf(user.chatId to user))
                val handler = handler(llm, flow, FakeDialogs(), reminders)
                val menu = requireNotNull(handler.handleReply(user.chatId, "покажи все счета", "menu"))
                saveDelivered(store, "menu", menu)
                val reply = requireNotNull(handler.handleReply(user.chatId, text, "follow-up"))
                assertEquals(texts.get("reply.clarify_expense"), reply.text)
                assertTrue(reminders.calls.isEmpty())
            }
        }

    @Test
    fun `creation and topic clarification in one package do not execute creation`() =
        runTest {
            val calls =
                listOf(
                    ToolCall("create", "create_reminder", """{"text":"Дача","when":{"time":"10:00"}}"""),
                    ToolCall("clarify", "assistant_reply", """{"topic":"clarify_topic"}"""),
                )
            val llm = FakeLlm(ChatMessage(Role.ASSISTANT, null, calls))
            val reminders = FakeCore(mapOf(user.chatId to user))
            val reply =
                requireNotNull(
                    handler(llm, flow(FixtureCore(), InMemoryAgentStore()), reminderCore = reminders)
                        .handleReply(user.chatId, "давай с дачей", "mixed"),
                )
            assertEquals(texts.get("reply.clarify_topic"), reply.text)
            assertTrue(reminders.calls.isEmpty())
        }

    @Test
    fun `explicit reminder request can switch away from the latest expense list`() =
        runTest {
            val store = InMemoryAgentStore()
            val core = FixtureCore()
            val reminders = FakeCore(mapOf(user.chatId to user), ToolResult("""{"reminders":[]}""", false))
            val llm = FakeLlm(ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("list", "list_reminders", "{}"))))
            val handler = handler(llm, flow(core, store), FakeDialogs(), reminders)
            saveDelivered(store, "menu", requireNotNull(handler.handleReply(user.chatId, "покажи все счета", "menu")))
            handler.handleReply(user.chatId, "покажи мои напоминания", "switch")
            assertEquals(listOf("list_reminders"), reminders.calls.map { it.second })
            assertEquals(listOf("accounts", "dialog_context"), core.requests.map { it.string("action") })
        }

    @Test
    fun `delete scope clarification continues with the exact chosen scope after restart`() =
        runTest {
            for ((text, scope) in listOf("только архив" to "archive", "все счета" to "all")) {
                val store = InMemoryAgentStore()
                val core = FixtureCore()
                val dialogs = FakeDialogs()
                val llm = FakeLlm()
                val flow = flow(core, store)
                val view = flow.intent(user, "summary", """{"action":"view","account":"Дача"}""", null, now)
                saveDelivered(store, "summary", view)
                val session = dialogs.open(user.id, user.chatId, now)
                dialogs.append(session.id, user.id, "summary", Role.ASSISTANT, view.text, now)
                val question = requireNotNull(handler(llm, flow, dialogs).handleReply(user.chatId, "удали все", "question"))
                assertTrue(question.text.startsWith("Что удалить"))
                saveDelivered(store, "question", question)
                flow.sent(user.id, user.chatId, 501, question.parts.single().operationKey, "question")
                val expiredFlow = ExpenseFlow(core, store, Clock.fixed(now.plusSeconds(3600), ZoneOffset.UTC))
                val expired = requireNotNull(handler(llm, expiredFlow).handleReply(user.chatId, text, "expired", 501))
                assertTrue(expired.text.contains("карточка"))
                assertTrue(core.requests.none { it.boolean("preview") })
                val replyId = 501L.takeIf { scope == "all" }
                val reply = requireNotNull(handler(llm, flow(core, store), dialogs).handleReply(user.chatId, text, "answer", replyId))
                assertTrue(reply.buttons.isNotEmpty())
                assertEquals(scope, core.requests.single { it.boolean("preview") }.string("scope"))
                assertTrue(llm.requests.isEmpty())
                assertTrue(core.commits.isEmpty())
            }
        }

    @Test
    fun `natural reminder commands switch away from the latest expense list`() =
        runTest {
            for ((text, name, args) in listOf(
                Triple(
                    "сири, напомни завтра в 10 позвонить маме",
                    "create_reminder",
                    """{"text":"Позвонить маме","when":{"time":"10:00"}}""",
                ),
                Triple("завтра в 10 напомни позвонить маме", "create_reminder", """{"text":"Позвонить маме","when":{"time":"10:00"}}"""),
                Triple(
                    "пожалуйста напомни завтра позвонить маме",
                    "create_reminder",
                    """{"text":"Позвонить маме","when":{"time":"10:00"}}""",
                ),
                Triple("что у меня на завтра?", "list_reminders", "{}"),
                Triple("удали все напоминания", "delete_reminder", """{"scope":"all"}"""),
            )) {
                val turn = Conversation(answer(name, args))
                turn.send("покажи все счета")
                val reply = turn.send(text)
                val expected = if (name == "delete_reminder") "list_reminders" else name
                assertEquals(listOf(expected), turn.reminders.calls.map { it.second }, text)
                assertEquals(listOf("accounts", "dialog_context"), turn.expenses.requests.map { it.string("action") }, text)
                if (name == "delete_reminder") assertTrue(reply.buttons.isNotEmpty(), text)
                val request = turn.llm.requests.single()
                assertTrue(request.tools.any { it.name == EXPENSE_TOOL })
                assertTrue(request.tools.any { it.name == "create_reminder" })
            }
        }

    @Test
    fun `expense clarification and intent cannot override an explicit reminder`() =
        runTest {
            for (model in listOf(
                answer("assistant_reply", """{"topic":"clarify_expense"}"""),
                answer(EXPENSE_TOOL, """{"action":"view","account":"Дача"}"""),
            )) {
                val turn = Conversation(model)
                turn.send("покажи все счета")
                val reply = turn.send("напомни завтра оплатить счет")
                assertEquals(texts.get("reply.clarify"), reply.text)
                assertTrue(reply.parts.isEmpty())
                assertEquals(listOf("accounts", "dialog_context"), turn.expenses.requests.map { it.string("action") })
                assertTrue(turn.reminders.calls.isEmpty())
            }
        }

    @Test
    fun `expense hint and neutral clarification reject a mixed mutation package`() =
        runTest {
            val create = ToolCall("create", "create_reminder", """{"text":"Дача","when":{"time":"10:00"}}""")
            val clarify = ToolCall("clarify", "assistant_reply", """{"topic":"clarify_topic"}""")
            val expense = ToolCall("purchase", EXPENSE_TOOL, """{"action":"purchase","account":"Дача"}""")
            for (calls in listOf(listOf(create, clarify), listOf(create, expense), listOf(expense, create))) {
                val turn = Conversation(ChatMessage(Role.ASSISTANT, null, calls))
                turn.send("покажи все счета")
                assertEquals(texts.get("reply.clarify_expense"), turn.send("а что с дачей").text)
                assertTrue(turn.reminders.calls.isEmpty())
                assertTrue(turn.expenses.requests.none { it.boolean("preview") })
                assertTrue(turn.expenses.commits.isEmpty())
            }
        }

    @Test
    fun `domain choice continues deletion in a fresh session with or without reply and restart`() =
        runTest {
            for (quoted in listOf(false, true)) {
                for (restart in listOf(false, true)) {
                    for ((text, scope) in listOf(
                        "счета" to "all",
                        " СЧЁТА! " to "all",
                        "все счета" to "all",
                        "общие счета" to "all",
                        "про счета" to "all",
                        "напоминания" to null,
                        "все напоминания" to null,
                        "про напоминания" to null,
                        "архив" to "archive",
                        "только архив" to "archive",
                        "архивные счета" to "archive",
                    )) {
                        val turn = Conversation()
                        assertEquals(texts.get("reply.clarify_topic"), turn.send("удали все", bind = true).text)
                        if (restart) turn.restart()
                        val reply = turn.send(text, replyTo = 501L.takeIf { quoted })
                        assertTrue(reply.buttons.isNotEmpty(), "$text, reply=$quoted, restart=$restart: ${reply.text}")
                        assertEquals(
                            scope,
                            turn.expenses.requests
                                .singleOrNull { it.boolean("preview") }
                                ?.string("scope"),
                        )
                        assertEquals(
                            if (scope == null) listOf("list_reminders") else emptyList<String>(),
                            turn.reminders.calls.map { it.second },
                        )
                        assertTrue(turn.llm.requests.isEmpty())
                        turn.assertNoDeletes()
                    }
                }
            }
        }

    @Test
    fun `invalid abandoned or expired domain choices never prepare deletion`() =
        runTest {
            for ((interruption, answer) in listOf(
                "отмена" to "счета",
                "не надо" to "счета",
                "передумала" to "счета",
                "/help" to "счета",
                "напомни завтра купить хлеб" to "счета",
                null to "все кроме Дачи",
                null to "да",
                null to "нет",
                null to "все",
            )) {
                val deleteAll = answer("delete_reminder", """{"scope":"all"}""")
                val turn = Conversation(deleteAll, deleteAll)
                turn.send("удали все", bind = true)
                interruption?.let { turn.send(it) }
                assertTrue(turn.send(answer).buttons.isEmpty(), answer)
                if (interruption != null) assertTrue(turn.send("счета", replyTo = 501).buttons.isEmpty())
                assertTrue(turn.expenses.requests.none { it.boolean("preview") })
                turn.assertNoDeletes()
            }

            for (quoted in listOf(false, true)) {
                val expired = Conversation()
                expired.send("удали все", bind = true)
                expired.restart(Clock.fixed(now.plusSeconds(3601), ZoneOffset.UTC))
                assertEquals(texts.get("reply.topic_expired"), expired.send("счета", replyTo = 501L.takeIf { quoted }).text)
                assertTrue(expired.expenses.requests.none { it.boolean("preview") })
                assertTrue(expired.llm.requests.isEmpty())
                expired.assertNoDeletes()
            }
        }

    @Test
    fun `neutral clarification without an action never prepares deletion`() =
        runTest {
            val turn =
                Conversation(
                    answer("assistant_reply", """{"topic":"clarify_topic"}"""),
                    answer("assistant_reply", """{"topic":"clarify_expense"}"""),
                )
            turn.send("а что дальше?", bind = true)
            assertTrue(turn.send("счета").buttons.isEmpty())
            assertTrue(turn.expenses.requests.none { it.boolean("preview") })
            turn.assertNoDeletes()
        }

    @Test
    fun `each expense command can follow a reminder turn`() =
        runTest {
            val purchase =
                answer(
                    EXPENSE_TOOL,
                    """{"action":"purchase","account":"Дача",
                        "purchases":[{"description":"еда","amount":"3000","payer":"Аня","all":true}]}""",
                )
            val listing = answer("list_reminders", "{}")

            val buying = Conversation(listing, purchase)
            buying.send("покажи мои напоминания")
            assertTrue(buying.send("Аня - 3000 еда").buttons.isNotEmpty())
            assertEquals(
                "purchase",
                buying.expenses.requests
                    .single { it.boolean("preview") }
                    .string("action"),
            )

            val accounts = Conversation(listing)
            accounts.send("покажи мои напоминания")
            accounts.send("покажи все счета")
            assertEquals(listOf("dialog_context", "accounts"), accounts.expenses.requests.map { it.string("action") })
            assertEquals(1, accounts.llm.requests.size)

            val balance = Conversation(answer(EXPENSE_TOOL, """{"action":"view","account":"Дача"}"""))
            balance.send("напомни купить хлеб завтра")
            assertTrue(balance.send("сколько я должен по даче").text.contains("Дача"))
            assertTrue(balance.expenses.requests.any { it.string("action") == "snapshot" })
            assertEquals(listOf("create_reminder"), balance.reminders.calls.map { it.second })

            val deletion = Conversation(listing)
            deletion.send("покажи мои напоминания")
            assertTrue(deletion.send("удали счет Дача").buttons.isNotEmpty())
            assertEquals(
                "delete_account",
                deletion.expenses.requests
                    .single { it.boolean("preview") }
                    .string("action"),
            )
            assertEquals(1, deletion.llm.requests.size)
            listOf(buying, accounts, balance, deletion).forEach { it.assertNoDeletes() }
        }

    @Test
    fun `four successive topic switches keep both schemas and retain structured context`() =
        runTest {
            val list = answer("list_reminders", "{}")
            val view = answer(EXPENSE_TOOL, """{"action":"view","account":"Дача"}""")
            val turn = Conversation(list, view, list, view)
            turn.send("покажи все счета")
            turn.send("что у меня на завтра?")
            turn.send("сколько я должен по даче")
            turn.send("покажи мои напоминания")
            turn.send("сколько я должен по даче")
            assertEquals(listOf("list_reminders", "list_reminders"), turn.reminders.calls.map { it.second })
            assertEquals(2, turn.expenses.requests.count { it.string("action") == "snapshot" })
            assertEquals(4, turn.llm.requests.size)
            turn.llm.requests.forEachIndexed { index, request ->
                assertTrue(request.tools.any { it.name == EXPENSE_TOOL })
                assertTrue(request.tools.any { it.name == "list_reminders" })
                val latest =
                    request.messages
                        .last { it.role == Role.USER }
                        .content
                        .orEmpty()
                val isReminder = index % 2 == 0
                assertTrue(latest.contains(texts.get(if (isReminder) "context.topic_reminder" else "context.topic_expense")))
                assertTrue(latest.contains("Справочник счетов"))
                assertEquals(isReminder, latest.contains("Последний экран расходов"), "Ход $index")
                assertTrue(request.messages.count { it.role == Role.USER } > 1)
            }
            turn.assertNoDeletes()
        }

    @Test
    fun `explicit expense requests reject reminder clarifications and ambiguous mutations`() =
        runTest {
            val list = answer("list_reminders", "{}")
            val models =
                listOf(
                    answer("assistant_reply", """{"topic":"missing_time"}"""),
                    answer("list_reminders", "{}"),
                    answer(EXPENSE_TOOL, """{"action":"purchase","purchases":[{"description":"еда","amount":"3000"}]}"""),
                )
            for (model in models) {
                val turn = Conversation(list, model)
                turn.send("покажи мои напоминания")
                assertEquals(texts.get("reply.clarify_expense"), turn.send("сколько я должен по даче").text)
                assertEquals(listOf("list_reminders"), turn.reminders.calls.map { it.second })
                assertTrue(turn.expenses.requests.none { it.boolean("preview") })
                turn.assertNoDeletes()
            }

            for (input in listOf("а что с дачей", "в 10", "напоминания", "что у меня на завтра?")) {
                val ambiguous = Conversation(answer("create_reminder", """{"text":"Дача","when":{"time":"10:00"}}"""))
                assertTrue(ambiguous.send(input).buttons.isEmpty())
                assertTrue(ambiguous.reminders.calls.isEmpty(), input)
            }
        }

    @Test
    fun `owner clarification keeps both purchases after another question and restart`() =
        runTest {
            val turn =
                Conversation(
                    answer(
                        EXPENSE_TOOL,
                        """{"action":"purchase","account":"Дача","purchases":[
                    {"description":"бензин туда","amount":"2500","payer":"я"},
                    {"description":"бензин обратно","amount":"500","payer":"я"}]}""",
                    ),
                    answer("assistant_reply", """{"topic":"clarify_expense"}"""),
                )
            val question = "дача: за бензин туда платила я, 2500, обратно тоже я, 500"
            assertEquals("Кто из участников — ты?", turn.send(question).text)
            turn.send("счет Дача")
            val prompt =
                turn.llm.requests
                    .last()
                    .messages
            assertTrue(prompt.any { it.content == question })
            assertTrue(
                prompt
                    .last()
                    .content
                    .orEmpty()
                    .contains("\"expected\":\"owner\""),
            )
            turn.restart()
            assertTrue(turn.send("Настя").buttons.isNotEmpty())
            val purchases =
                turn.expenses.requests
                    .single { it.boolean("preview") }
                    .rows("purchases")
            assertEquals(listOf(250000L, 50000L), purchases.map { it.number("kopecks") })
            assertTrue(purchases.all { it.number("payer") == 12L })
            assertEquals(2, turn.llm.requests.size)
            turn.assertNoDeletes()
        }

    @Test
    fun `a model can add several named participants to the last account without a topic keyword`() =
        runTest {
            val turn =
                Conversation(
                    answer(EXPENSE_TOOL, """{"action":"view","account":"Дача"}"""),
                    answer(EXPENSE_TOOL, """{"action":"add_person","names":["я","Маша","Аня"]}"""),
                )
            turn.send("покажи счет Дача")
            val reply = turn.send("добавь участников - я, Маша, Аня")
            assertTrue(reply.text.contains("Дача"), reply.text)
            val card =
                turn.store.findOperation(
                    UUID.fromString(
                        reply.buttons
                            .first()
                            .first()
                            .data
                            .substringAfterLast(':'),
                    ),
                )
            val body = requireNotNull(card).first.body.obj("request")
            assertEquals(8L, body.number("account"))
            assertEquals(0L, body.number("owner_position"))
            assertEquals("""["Маша","Маша","Аня"]""", body["names"].toString())
            assertTrue(
                turn.llm.requests
                    .last()
                    .messages
                    .last()
                    .content
                    .orEmpty()
                    .contains("Настя"),
            )
            turn.assertNoDeletes()
        }

    @Test
    fun `creation asks for a missing name and avoids empty participants line`() =
        runTest {
            val turn = Conversation()
            assertEquals("Как назовём счёт?", turn.send("создай новый счет").text)
            turn.restart()
            val reply = turn.send("Пример")
            assertEquals("Открыть счёт «Пример» без участников?", reply.text)
            assertTrue(reply.buttons.isNotEmpty())
            assertTrue(turn.llm.requests.isEmpty())
        }

    @Test
    fun `annotated owner name is normalized and legacy record still resolves self`() =
        runTest {
            for (name in listOf("Настя (я)", "я (Настя)")) {
                val turn = Conversation(answer(EXPENSE_TOOL, """{"action":"create","name":"Дача","names":["$name","Маша","Аня"]}"""))
                val reply = turn.send("открой счет Дача - я, Маша и Аня")
                val card =
                    turn.store.findOperation(
                        UUID.fromString(
                            reply.buttons
                                .first()
                                .first()
                                .data
                                .substringAfterLast(':'),
                        ),
                    )
                val body = requireNotNull(card).first.body.obj("request")
                assertEquals(0L, body.number("owner_position"))
                assertEquals("""["Настя","Маша","Аня"]""", body["names"].toString())
                val people = ExpensePeople(json("""{"account":{},"people":[{"name":"$name","id":9}]}"""))
                assertEquals(9L, people.id("я"))
                assertEquals(9L, people.id("Настя"))
            }
        }

    @Test
    fun `model can interpret a compound name only during a live creation request`() =
        runTest {
            val call = answer(EXPENSE_TOOL, """{"action":"create","name":"Летняя дача"}""")
            val turn = Conversation(call)
            turn.send("создай новый счет")
            val card = turn.send("пусть будет Летняя дача")
            assertTrue(card.buttons.isNotEmpty(), card.text)
            assertTrue(card.text.contains("Летняя дача"))
            val cancelled = Conversation()
            cancelled.send("создай новый счет")
            assertEquals("Отменил.", cancelled.send("отмена").text)
        }

    @Test
    fun `model switches from reminders to an expense with evidence outside topic patterns`() =
        runTest {
            val purchase =
                answer(
                    EXPENSE_TOOL,
                    """{"action":"purchase","account":"Дача",
                "purchases":[{"description":"такси","amount":"750","payer":"Аня"}]}""",
                )
            for (amount in listOf("750", "950")) {
                val turn = Conversation(answer("list_reminders", "{}"), purchase)
                turn.send("покажи мои напоминания")
                val reply = turn.send("с Ани $amount за такси")
                assertEquals(amount == "750", reply.buttons.isNotEmpty(), reply.text)
                assertEquals(amount == "750", turn.expenses.requests.any { it.boolean("preview") })
                assertTrue(turn.expenses.commits.isEmpty())
            }
        }

    private fun answer(
        name: String,
        args: String,
    ) = ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("call", name, args)))

    private inner class Conversation(
        vararg model: ChatMessage,
    ) {
        val store = InMemoryAgentStore()
        val dialogs = FakeDialogs()
        val expenses = FixtureCore()
        private val reminder =
            """{"id":17,"kind":"one_time","text":"Позвонить маме","timezone":"Europe/Moscow",
                "status":"active","schedule":{"at_local":"2026-07-13T10:00"},"next_at_local":"2026-07-13T10:00"}"""
        val reminders =
            FakeCore(
                mapOf(user.chatId to user),
                ToolResult(
                    """{"status":"created","reminder":$reminder,"reminders":[$reminder],"fingerprint":"fixture"}""",
                    false,
                ),
            )
        val llm = FakeLlm(*model)
        private var handler = createHandler(clock)
        private var event = 0

        fun restart(currentClock: Clock = clock) {
            handler = createHandler(currentClock)
        }

        suspend fun send(
            text: String,
            replyTo: Long? = null,
            bind: Boolean = false,
        ): BotReply {
            val id = "turn-${++event}"
            val reply = requireNotNull(handler.handleReply(user.chatId, text, id, replyTo))
            saveDelivered(store, id, reply)
            if (bind) {
                val part = reply.parts.singleOrNull()
                ReminderReplyLinks(store, dialogs, clock).sent(id, user.chatId, 501, part?.reply ?: reply, part?.operationKey)
            }
            return reply
        }

        private fun createHandler(clock: Clock) =
            MessageHandler(
                reminders,
                llm,
                PromptBuilder.fromResources(texts),
                ReplyRenderer(texts),
                texts,
                clock,
                actions = ReminderActions(reminders, store, McpOperations(store, reminders), ReplyRenderer(texts), texts, clock),
                dialogs = dialogs,
                expenses = ExpenseFlow(expenses, store, clock),
                store = store,
            )

        fun assertNoDeletes() {
            assertTrue(expenses.commits.isEmpty())
            assertTrue(reminders.calls.none { it.second == "delete_reminder" })
        }
    }

    private suspend fun saveDelivered(
        store: InMemoryAgentStore,
        event: String,
        reply: BotReply,
    ) {
        store.beginEvent(EventSnapshot(Incoming(event, user.chatId), user, null))
        store.finishWithParts(event, reply)
        store.delivered(event)
    }

    private val user = CoreUser(7, 42, "active", "Маша", "female", "Europe/Moscow")
    private val now = Instant.parse("2026-07-12T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val texts = Texts.load("texts/agent.properties")

    private fun flow(
        core: SystemCore,
        store: InMemoryAgentStore,
    ) = ExpenseFlow(core, store, clock)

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
        private val archivedName: String? = null,
    ) : SystemCore {
        val requests = mutableListOf<JsonObject>()
        val commits = mutableListOf<UUID>()

        override suspend fun request(
            method: String,
            path: String,
            body: JsonObject?,
            operationId: UUID?,
        ): RestReply {
            val request = requireNotNull(body)
            requests += request
            if (operationId != null) commits += operationId
            val active = """{"id":8,"name":"Дача","version":1,"timezone":"Europe/Moscow"}"""
            val archive = """{"id":9,"name":"${archivedName ?: "Поездка"}","version":2,"archived_at":"$now","timezone":"Europe/Moscow"}"""
            val account = if (request.number("account") == 9L) archive else active
            val snapshot = """{"account":$account,"total":0,"count":0,"owner_participant":10,
                "balances":[],"people":[{"id":10,"name":"Аня","active":true},{"id":11,"name":"Маша","active":true},{"id":12,"name":"Настя","active":true}]}"""
            val scope = request.string("scope")
            val accounts = if (scope == "all") "$active,$archive" else archive
            val response =
                when (request.string("action")) {
                    "accounts" -> """{"accounts":[$active]}"""
                    "archive_list" -> if (archivedName == null) """{"accounts":[]}""" else """{"accounts":[$archive]}"""
                    "dialog_context" ->
                        """{"accounts":[{"name":"Дача","people":["Аня","Маша","Настя"],"owner":"Аня","categories":["Еда"]}]}"""
                    "snapshot" -> snapshot
                    "purchase" -> """{"snapshot":$snapshot,"after":[]}"""
                    "delete_account" -> """{"snapshot":$snapshot,"entry_count":0}"""
                    "delete_accounts" -> """{"scope":"$scope","fingerprint":"fixture","accounts":[$accounts]}"""
                    else -> """{"accounts":[]}"""
                }
            return RestReply(200, json(response))
        }
    }

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject
}
