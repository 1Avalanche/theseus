package theseus.agent.eval

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.LlmClient
import theseus.agent.llm.LlmRequest
import theseus.agent.llm.LlmResponse
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall
import theseus.agent.pipeline.FakeDialogs
import theseus.agent.pipeline.ReminderActions
import theseus.agent.pipeline.ReplyRenderer
import theseus.agent.system.BotReply
import theseus.agent.system.EventSnapshot
import theseus.agent.system.InMemoryAgentStore
import theseus.agent.system.Incoming
import theseus.agent.system.McpOperations
import theseus.agent.system.ReminderReplyLinks
import theseus.agent.system.RestReply
import theseus.agent.system.SystemCore
import theseus.agent.system.finishWithParts
import theseus.agent.system.replyParts
import theseus.agent.texts.Texts
import theseus.core.domain.reminder.ReminderStatus
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDateTime

class EvalRunnerTest {
    @Test fun `id continues named reminder deletion after restart with or without a quote`() =
        runBlocking {
            for (quoted in listOf(false, true)) {
                val dialog = CatChoiceDialog()
                val original = dialog.harness.state.toMap()
                val choices = dialog.send("удали напоминание про кота")
                assertTrue(choices.text.contains("ID 50: «Гладить кота»"), choices.text)
                assertTrue(choices.text.contains("ID 51: «Чесать кота»"), choices.text)
                assertFalse(choices.text.contains("ID 38"), choices.text)

                val card = dialog.send("51", replyTo = dialog.lastMessageId.takeIf { quoted })
                assertTrue(card.text.contains("Чесать кота"), card.text)
                assertEquals(original, dialog.harness.state)

                val receipt = dialog.confirm(card)
                assertTrue(receipt.text.contains("Удалил"), receipt.text)
                val deleted = original.getValue(51).copy(status = ReminderStatus.DELETED, nextFireAt = null)
                assertEquals(original + (51L to deleted), dialog.harness.state)
            }
        }

    @Test fun `an unoffered id repeats the same reminder choice and a new command clears it`() =
        runBlocking {
            val dialog = CatChoiceDialog()
            dialog.send("удали напоминание про кота")
            val calls = dialog.harness.executed.toList()
            val rejected = dialog.send("38")
            assertEquals(dialog.texts.get("reply.reminder_choice_repeat"), rejected.text)
            assertTrue(rejected.buttons.isEmpty())
            assertEquals(calls, dialog.harness.executed)
            val card = dialog.send("ID 51")
            assertTrue(card.buttons.isNotEmpty(), card.text)

            dialog.send("удали напоминание про кота")
            dialog.send("/help")
            val afterHelp = dialog.send("51", llm = script(ToolCall("clarify", "assistant_reply", """{"topic":"clarify"}""")))
            assertTrue(afterHelp.buttons.isEmpty())
            assertTrue(
                dialog.harness.state.values
                    .all { it.status == ReminderStatus.ACTIVE },
            )
        }

    @Test fun `model requested reminder choice keeps the original deletion across turns`() =
        runBlocking {
            val dialog = CatChoiceDialog()
            val model =
                script(
                    ToolCall("find", "find_reminders", """{"query":"кошку"}"""),
                    ToolCall("choose", "assistant_reply", """{"topic":"choose_reminder"}"""),
                )
            val choices = dialog.send("удали напоминание про кошку", llm = model)
            assertTrue(choices.text.startsWith(dialog.texts.get("reply.reminder_delete_choice")), choices.text)
            assertTrue(choices.text.contains("ID 51"))
            val card = dialog.send("51")
            assertTrue(card.text.contains("Чесать кота"), card.text)
            assertTrue(card.buttons.isNotEmpty(), card.text)
            assertTrue(
                dialog.harness.state.values
                    .all { it.status == ReminderStatus.ACTIVE },
            )
        }

    @Test fun `a reminder choice expires without another lookup`() =
        runBlocking {
            val dialog = CatChoiceDialog()
            dialog.send("удали напоминание про кота")
            dialog.send("38")
            val later = catSeriesHarness("2026-11-02T11:00")
            val handler = later.handler(script(), dialog.store, dialog.dialogs, unusedSystem)
            val reply = requireNotNull(handler.handleReply(1, "51", "expired-cat-choice"))
            assertEquals(dialog.texts.get("reply.topic_expired"), reply.text)
            assertTrue(later.executed.isEmpty())
        }

    private inner class CatChoiceDialog {
        val harness =
            catSeriesHarness().apply {
                val series = state.remove(31)!!
                state[38] = series.copy(id = 38, text = "Проверить пачки трейсов на самсе")
                state[50] = series.copy(id = 50, text = "Гладить кота")
                state[51] = series.copy(id = 51, text = "Чесать кота")
            }
        val texts = Texts.load("texts/agent.properties")
        val store = InMemoryAgentStore()
        val dialogs = FakeDialogs()
        var lastMessageId = 200L
            private set

        suspend fun send(
            text: String,
            replyTo: Long? = null,
            llm: LlmClient = script(),
        ): BotReply {
            val user = requireNotNull(harness.core.findUserByChat(1))
            val messageId = ++lastMessageId
            val eventId = "cat-choice-$messageId"
            val input = Incoming(eventId, 1, text, replyMessageId = replyTo)
            store.beginEvent(EventSnapshot(input, user, null, dialogue = true))
            val handler = harness.handler(llm, store, dialogs, unusedSystem)
            val reply = requireNotNull(handler.handleReply(1, text, eventId, replyTo))
            store.finishWithParts(eventId, reply)
            val snapshot = Json.decodeFromString<BotReply>(Json.encodeToString(reply))
            store.finishEvent(eventId, snapshot)
            for (part in store.replyParts(eventId, snapshot)) {
                ReminderReplyLinks(store, dialogs, harness.clock).sent(eventId, 1, messageId, part.reply, part.operationKey)
            }
            store.delivered(eventId)
            return reply
        }

        suspend fun confirm(card: BotReply): BotReply {
            val user = requireNotNull(harness.core.findUserByChat(1))
            val operations = McpOperations(store, harness.core)
            val actions = ReminderActions(harness.core, store, operations, ReplyRenderer(texts), texts, harness.clock)
            val accept = card.buttons.flatten().single { it.text == "Удалить" }
            return requireNotNull(actions.callback(Incoming("cat-delete-confirm", 1, callback = accept.data), user))
        }
    }

    @Test fun `reply deletes a delivered reminder after confirmation`() = deleteDeliveredReminder("удали это напоминание", 100)

    @Test fun `delete delivered reminder by name`() = deleteDeliveredReminder("удали напоминание про корм коту", null)

    private fun deleteDeliveredReminder(
        text: String,
        replyTo: Long?,
    ) = runBlocking {
        val harness = traceHarness()
        val original = harness.state.getValue(42)
        val firedAt = LocalDateTime.parse("2026-12-18T16:00")
        val delivered =
            original.copy(
                text = "Купить корм коту",
                startLocal = firedAt,
                status = ReminderStatus.DONE,
                nextFireAt = null,
                lastFiredAt = firedAt.atZone(original.timezone).toInstant(),
            )
        harness.state[42] = delivered
        val before = harness.state.toMap()
        val store = InMemoryAgentStore()
        val handler =
            harness.handler(
                script(),
                store,
                FakeDialogs(),
                SystemCore { method, path, _, _ ->
                    assertEquals("GET", method)
                    assertEquals("/deliveries/by-message?user_id=1&message_id=100", path)
                    RestReply(200, objectJson("""{"reminder_id":42,"occurrence_local":"$firedAt"}"""))
                },
            )
        val reply = requireNotNull(handler.handleReply(1, text, "remove-cat-food", replyTo))
        assertTrue(reply.text.contains("Купить корм коту"), reply.text)
        val accept = reply.buttons.flatten().single { it.text == "Удалить" }
        assertEquals(before, harness.state)

        val texts = Texts.load("texts/agent.properties")
        val operations = McpOperations(store, harness.core)
        val actions = ReminderActions(harness.core, store, operations, ReplyRenderer(texts), texts, harness.clock)
        val user = requireNotNull(harness.core.findUserByChat(1))
        val confirmed = requireNotNull(actions.callback(Incoming("confirm-cat-food", 1, callback = accept.data), user))
        assertTrue(confirmed.text.contains("Удалил"), confirmed.text)
        assertEquals(before + (42L to delivered.copy(status = ReminderStatus.DELETED)), harness.state)
    }

    @Test fun `tomorrow morning creates through core without a model round`() =
        runBlocking {
            val harness = traceHarness("2026-12-18T23:59")
            val handler = harness.handler(script(), InMemoryAgentStore(), FakeDialogs(), SystemCore { _, _, _, _ -> error("REST") })
            val reply = requireNotNull(handler.handleReply(1, "напомни сходить в озон завтра утром", "ozon", null))
            assertTrue(reply.text.contains("завтра в 09:00"), reply.text)
            assertEquals(
                LocalDateTime.of(2026, 12, 19, 9, 0),
                harness.state.values
                    .single { it.text.equals("сходить в озон", true) }
                    .startLocal,
            )
        }

    @Test fun `reply to a delivered one time reminder uses confirmation with the quoted id`() =
        runBlocking {
            val harness = traceHarness()
            val original = harness.state.toMap()
            val handler =
                harness.handler(
                    script(),
                    InMemoryAgentStore(),
                    FakeDialogs(),
                    SystemCore { _, _, _, _ -> RestReply(200, objectJson("""{"reminder_id":42,"occurrence_local":"2026-12-18T16:00"}""")) },
                )
            val reply = requireNotNull(handler.handleReply(1, "удали вообще", "remove-parcel", 100))
            assertTrue(reply.text.contains("Забрать посылку"), reply.text)
            assertEquals(
                "Удалить",
                reply.buttons
                    .flatten()
                    .first()
                    .text,
            )
            assertEquals(original, harness.state)
        }

    @Test fun `series clarification remains bound to the reminder`() =
        runBlocking {
            val harness =
                EvalHarness(data(), objectJson("""{"id":"series-delete","fixture":"base","input":"удали","expect":{"calls":[]}}"""))
            val store = InMemoryAgentStore()
            val dialogs = FakeDialogs()
            val user = requireNotNull(harness.core.findUserByChat(1))
            val original = harness.state.toMap()
            val system = SystemCore { _, _, _, _ -> RestReply(200, objectJson("""{"reminder_id":12}""")) }
            val handler = harness.handler(script(), store, dialogs, system)
            store.beginEvent(EventSnapshot(Incoming("series-question", 1, "удали"), user, null, dialogue = true))
            val question = requireNotNull(handler.handleReply(1, "удали", "series-question", 99))
            assertTrue(question.text.contains("всю серию"), question.text)
            ReminderReplyLinks(store, dialogs, harness.clock).sent("series-question", 1, 200, question)
            assertEquals(12L, dialogs.replyTarget(1, 200, harness.clock.instant())?.reminderId)
            val confirmation = requireNotNull(handler.handleReply(1, "удали всю серию", "series-confirm", 200))
            assertTrue(confirmation.buttons.isNotEmpty(), confirmation.text)
            assertTrue(confirmation.text.contains("Выпить таблетки"), confirmation.text)
            assertEquals(original, harness.state)
        }

    @Test fun `plain series scope answer after restart prepares deletion of the quoted reminder`() =
        runBlocking {
            val harness = catSeriesHarness()
            val original = harness.state.toMap()
            val store = InMemoryAgentStore()
            val dialogs = FakeDialogs()
            val user = requireNotNull(harness.core.findUserByChat(1))
            askCatSeriesScope(harness, store, dialogs)
            store.delivered("cat-scope")

            val restarted = harness.handler(script(), store, dialogs, unusedSystem)
            val reply = requireNotNull(restarted.handleReply(1, "всю серию", "cat-series"))
            assertTrue(reply.text.contains("Купить корм коту"), reply.text)
            val accept = reply.buttons.flatten().single { it.text == "Удалить" }
            assertEquals(original, harness.state)

            val texts = Texts.load("texts/agent.properties")
            val operations = McpOperations(store, harness.core)
            val actions = ReminderActions(harness.core, store, operations, ReplyRenderer(texts), texts, harness.clock)
            val confirmed = requireNotNull(actions.callback(Incoming("confirm-cat-series", 1, callback = accept.data), user))
            assertTrue(confirmed.text.contains("Удалил"), confirmed.text)
            assertEquals(ReminderStatus.DELETED, harness.state.getValue(31).status)
        }

    @Test fun `plain scope answer cannot resume an undelivered or superseded question`() =
        runBlocking {
            for (superseded in listOf(false, true)) {
                val harness = catSeriesHarness()
                val store = InMemoryAgentStore()
                val dialogs = FakeDialogs()
                askCatSeriesScope(harness, store, dialogs)
                val clarify = ToolCall("clarify", "assistant_reply", """{"topic":"clarify"}""")
                val handler = harness.handler(script(clarify), store, dialogs, unusedSystem)
                if (superseded) {
                    store.delivered("cat-scope")
                    handler.handleReply(1, "/help", "interruption")
                }
                val calls = harness.executed.toList()
                val reply = requireNotNull(handler.handleReply(1, "всю серию", "cat-series"))
                assertTrue(reply.buttons.isEmpty(), reply.text)
                assertEquals(calls, harness.executed)
                assertEquals(ReminderStatus.ACTIVE, harness.state.getValue(31).status)
            }
        }

    @Test fun `plain scope answer expires one hour after the question`() =
        runBlocking {
            val store = InMemoryAgentStore()
            val dialogs = FakeDialogs()
            askCatSeriesScope(catSeriesHarness(), store, dialogs)
            store.delivered("cat-scope")

            val later = catSeriesHarness("2026-11-02T11:00")
            val handler = later.handler(script(), store, dialogs, unusedSystem)
            val reply = requireNotNull(handler.handleReply(1, "всю серию", "cat-series"))
            assertEquals(Texts.load("texts/agent.properties").get("reply.topic_expired"), reply.text)
            assertTrue(reply.buttons.isEmpty())
            assertTrue(later.executed.isEmpty())
        }

    private fun catSeriesHarness(now: String = "2026-11-02T10:00"): EvalHarness =
        EvalHarness(
            data(),
            objectJson(
                """{"id":"cat-series-scope","fixture":"cat_reply","input":"удали это напоминание",
                    "context":{"now_local":"$now"},"expect":{"calls":[]}}""",
            ),
        ).apply {
            state[31] = state.getValue(31).copy(text = "Купить корм коту")
        }

    private suspend fun askCatSeriesScope(
        harness: EvalHarness,
        store: InMemoryAgentStore,
        dialogs: FakeDialogs,
    ) {
        val text = "удали это напоминание"
        val event = "cat-scope"
        val user = requireNotNull(harness.core.findUserByChat(1))
        val system = SystemCore { _, _, _, _ -> RestReply(200, objectJson("""{"reminder_id":31,"occurrence_local":"2026-11-02T10:00"}""")) }
        val handler = harness.handler(script(), store, dialogs, system)
        store.beginEvent(EventSnapshot(Incoming(event, 1, text, replyMessageId = 99), user, null, dialogue = true))
        val reply = requireNotNull(handler.handleReply(1, text, event, 99))
        assertEquals(Texts.load("texts/agent.properties").get("reply.delete_reply_scope"), reply.text)
        store.finishWithParts(event, reply)
        ReminderReplyLinks(store, dialogs, harness.clock).sent(event, 1, 200, reply)
        assertEquals(31L, dialogs.replyList(1, 200, harness.clock.instant())?.single()?.reminderId)
    }

    @Test fun `completed creation in history cannot execute alongside current request or alone`() =
        runBlocking {
            val harness = traceHarness()
            val original = harness.state.toMap()
            val stale =
                ToolCall("old", "create_reminder", """{"text":"Проверить пачки трейсов","when":{"after":{"minutes":2}}}""")
            val parcel =
                ToolCall("parcel", "create_reminder", """{"text":"Забрать посылку","when":{"after":{"days":1},"time":"09:00"}}""")
            for ((index, calls) in listOf(listOf(stale), listOf(stale, parcel)).withIndex()) {
                val dialogs = FakeDialogs()
                val now = harness.clock.instant()
                dialogs.append(1, 1, "old", Role.USER, "Напомни проверить пачки трейсов через 2 минуты", now)
                dialogs.append(1, 1, "old", Role.ASSISTANT, "Поставил: «Проверить пачки трейсов» — сегодня в 16:00.", now)
                val handler = harness.handler(batchModel(calls), InMemoryAgentStore(), dialogs, unusedSystem)
                val reply = requireNotNull(handler.handleReply(1, "Напомни забрать посылку в 09:00", "new-$index", null))
                assertTrue(reply.text.contains("Уточни"), reply.text)
                assertEquals(original, harness.state)
            }
        }

    @Test fun `intentional batch keeps duplicate and created messages separate after persistence`() =
        runBlocking {
            val harness = traceHarness()
            val store = InMemoryAgentStore()
            val dialogs = FakeDialogs()
            val text = "Напомни забрать посылку и купить хлеб завтра в 09:00"
            val user = requireNotNull(harness.core.findUserByChat(1))
            store.beginEvent(EventSnapshot(Incoming("batch", 1, text), user, null, dialogue = true))

            fun create(
                id: String,
                title: String,
            ): ToolCall = ToolCall(id, "create_reminder", """{"text":"$title","when":{"date":"2026-12-19","time":"09:00"}}""")

            val handler =
                harness.handler(
                    batchModel(listOf(create("parcel", "Забрать посылку"), create("bread", "Купить хлеб"))),
                    store,
                    dialogs,
                    SystemCore { _, _, _, _ -> error("REST") },
                )
            val reply = requireNotNull(handler.handleReply(1, text, "batch", null))
            store.finishWithParts("batch", reply)
            val snapshot = Json.decodeFromString<theseus.agent.system.BotReply>(Json.encodeToString(reply))
            assertTrue(snapshot.parts.isEmpty())
            val (duplicate, success) = store.replyParts("batch", snapshot)
            assertTrue(duplicate.reply.text.contains("посылку", true))
            assertTrue(duplicate.reply.buttons.isNotEmpty())
            assertTrue(success.reply.text.contains("Купить хлеб"))
            assertTrue(success.reply.buttons.isEmpty())
            ReminderReplyLinks(store, dialogs, harness.clock).sent("batch", 1, 200, success.reply, success.operationKey)
            assertEquals(
                harness.state.values
                    .single { it.text == "Купить хлеб" }
                    .id,
                dialogs.replyTarget(1, 200, harness.clock.instant())?.reminderId,
            )
        }

    @Suppress("LongMethod") // Проверяем состояние двух напоминаний после связанных реплик.
    @Test
    fun `reply chain keeps the viewed and moved reminder and rejects another target`() =
        runBlocking {
            val harness = traceHarness()
            val parcel = harness.state.getValue(42)
            val store = InMemoryAgentStore()
            val dialogs = FakeDialogs()
            val links = ReminderReplyLinks(store, dialogs, harness.clock)
            val system =
                SystemCore { _, path, _, _ ->
                    if (path == "/usage" || path.endsWith("/quota")) {
                        RestReply(200, objectJson("""{"exceeded":false}"""))
                    } else if (path.endsWith("message_id=100")) {
                        RestReply(200, objectJson("""{"reminder_id":41,"occurrence_local":"2026-12-18T16:00"}"""))
                    } else {
                        RestReply(404, objectJson("{}"))
                    }
                }
            val user = requireNotNull(harness.core.findUserByChat(1))

            suspend fun turn(
                outgoingId: Long,
                quotedId: Long?,
                text: String,
                vararg calls: ToolCall?,
            ): String {
                val event = "trace-$outgoingId"
                store.beginEvent(EventSnapshot(Incoming(event, 1, text), user, null, dialogue = true))
                val usage = theseus.agent.system.PersistentUsageRecorder(system, theseus.agent.system.OutgoingOperations(store, system))
                val handler = harness.handler(script(*calls), store, dialogs, system, usage)
                val reply = requireNotNull(handler.handleReply(1, text, event, quotedId))
                links.sent(event, 1, outgoingId, reply)
                return reply.text
            }

            val get = ToolCall("get", "get_reminder", """{"reminder_id":41}""")
            val show = ToolCall("show", "assistant_reply", """{"topic":"show_reminder"}""")
            val list = ToolCall("list", "list_reminders", "{}")
            assertTrue(turn(90, null, "Покажи список", list).contains("Посылку", ignoreCase = true))
            assertEquals(42L, dialogs.replyList(1, 90, harness.clock.instant())?.single()?.reminderId)
            val view = turn(101, 100, "Что это было?", get, show)
            assertTrue(view.contains("завершено"), view)
            assertEquals(41L, dialogs.replyTarget(1, 101, harness.clock.instant())?.reminderId)
            val wrong = ToolCall("wrong", "update_reminder", """{"reminder_id":42,"when":{"date":"2026-12-21"}}""")
            assertTrue(turn(102, 101, "Перенеси на понедельник", wrong).contains("Уточни"))
            assertTrue(turn(103, 999, "Перенеси на понедельник", wrong).contains("Не нашёл"))
            assertTrue(turn(107, 101, "Перенеси «Забрать посылку» на понедельник", get).contains("Уточни"))
            assertTrue(turn(114, 101, "Перенеси посылку на завтра", get).contains("Уточни"))
            assertFalse(turn(108, 101, "Перенеси на понедельник", show).contains("завершено"))
            val ask = ToolCall("ask", "assistant_reply", """{"topic":"missing_time"}""")
            turn(109, 101, "Перенеси", ask)
            assertEquals(41L, dialogs.replyTarget(1, 109, harness.clock.instant())?.reminderId)
            assertEquals(parcel, harness.state.getValue(42))

            val noAction = turn(106, 101, "Перенеси на понедельник", get, null)
            assertFalse(noAction.contains("завершено"), noAction)
            assertEquals(null, dialogs.replyTarget(1, 106, harness.clock.instant()))

            val move = ToolCall("move", "update_reminder", """{"reminder_id":41,"when":{"date":"2026-12-21","part_of_day":"morning"}}""")
            val moved = turn(104, 100, "Перенеси на понедельник утро", get, move)
            assertTrue(moved.contains("Отложил"), moved)
            assertEquals(LocalDateTime.of(2026, 12, 21, 9, 0), harness.state.getValue(41).startLocal)
            assertEquals(41L, dialogs.replyTarget(1, 104, harness.clock.instant())?.reminderId)

            val change = ToolCall("change", "update_reminder", """{"reminder_id":41,"when":{"time":"11:00"}}""")
            assertTrue(turn(105, 104, "Лучше в 11", change).contains("Изменил"))
            assertEquals(LocalDateTime.of(2026, 12, 21, 11, 0), harness.state.getValue(41).startLocal)
            assertEquals(parcel, harness.state.getValue(42))

            turn(110, null, "Покажи актуальный список", list)
            assertEquals(2, dialogs.replyList(1, 110, harness.clock.instant())?.size)
            val second = ToolCall("second", "resolve_reference", """{"number":2}""")
            assertTrue(turn(115, 110, "Вторник утром", second).contains("Укажи номер"))
            val moveParcel = ToolCall("parcel", "update_reminder", """{"reminder_id":42,"when":{"date":"2026-12-20"}}""")
            assertTrue(turn(111, 90, "Перенеси на 20 декабря", moveParcel).contains("Изменил"))
            assertEquals(LocalDateTime.of(2026, 12, 20, 9, 0), harness.state.getValue(42).startLocal)
            val beforeSearch = harness.state.toMap()
            val find = ToolCall("find", "find_reminders", """{"query":"пачки трейсов","include_done":true}""")
            assertTrue(turn(112, 999, "Перенеси пачки трейсов на 22 декабря", find).contains("Выбери номер"))
            assertEquals(beforeSearch, harness.state)
            val proposed = requireNotNull(dialogs.replyList(1, 112, harness.clock.instant()))
            val selected = proposed.indexOfFirst { it.reminderId == 41L } + 1
            assertTrue(selected > 0)
            val number = ToolCall("number", "resolve_reference", """{"number":$selected}""")
            val finalMove = ToolCall("final", "update_reminder", """{"reminder_id":41,"when":{"date":"2026-12-22","time":"11:00"}}""")
            assertTrue(turn(113, 112, "Пункт $selected, перенеси на 22 декабря в 11", number, finalMove).contains("Изменил"))
            assertEquals(LocalDateTime.of(2026, 12, 22, 11, 0), harness.state.getValue(41).startLocal)
            assertEquals(beforeSearch.getValue(42), harness.state.getValue(42))
        }

    @Test fun `explicit search can move a completed reminder without including it in ordinary search`() =
        runBlocking {
            val harness = traceHarness()
            val plain = harness.core.callTool(1, "find_reminders", objectJson("""{"query":"пачки трейсов"}"""))
            assertFalse(plain.text.contains("Проверить пачки трейсов"), plain.text)
            val response =
                harness.run(
                    script(
                        ToolCall("find", "find_reminders", """{"query":"пачки трейсов","include_done":true}"""),
                        ToolCall("move", "update_reminder", """{"reminder_id":41,"when":{"date":"2026-12-21"}}"""),
                    ),
                )
            assertTrue(response!!.text.contains("Отложил"), response.text)
            assertEquals(LocalDateTime.of(2026, 12, 21, 9, 0), harness.state.getValue(41).startLocal)
        }

    @Test fun `snoozing a delivery by reply preserves the recurring schedule`() =
        runBlocking {
            val case =
                objectJson(
                    """{"id":"recurring-delivery-reply","fixture":"cat_reply","input":"Напомни ещё раз вечером",
                    "reply_to":{"reminder_id":31,"occurrence_local":"2026-11-02T10:00"},"expect":{"calls":[]}}""",
                )
            val harness = EvalHarness(data(), case)
            val before = harness.state.getValue(31)
            val series = ToolCall("series", "update_reminder", """{"reminder_id":31,"scope":"series","recurrence":{"time":"19:00"}}""")
            val rejected = requireNotNull(harness.run(script(series)))
            assertTrue(rejected.text.contains("Уточни"), rejected.text)
            assertEquals(before, harness.state.getValue(31))
            val snooze = ToolCall("snooze", "snooze_reminder", """{"reminder_id":31,"when":{"part_of_day":"evening"}}""")
            val response = requireNotNull(harness.run(script(snooze)))
            val after = harness.state.getValue(31)
            assertTrue(response.text.contains("Отложил"), response.text)
            assertEquals(before.recurrenceRule, after.recurrenceRule)
            assertEquals(before.startLocal, after.startLocal)
            assertTrue(after.snoozedUntil != null)
        }

    @Test fun `another notification by hour can reactivate a completed reminder without moving another target`() =
        runBlocking {
            val case =
                objectJson(
                    """{"id":"done-hour-reply","fixture":"trace_reply","input":"Напомни ещё раз в 11",
                    "context":{"now_local":"2026-12-18T18:00"},
                    "reply_to":{"reminder_id":41,"occurrence_local":"2026-12-18T16:00"},"expect":{"calls":[]}}""",
                )
            val harness = EvalHarness(data(), case)
            val parcel = harness.state.getValue(42)
            val snooze = ToolCall("again", "snooze_reminder", """{"reminder_id":41,"when":{"time":"11:00"}}""")
            val reply = requireNotNull(harness.run(script(snooze)))
            assertTrue(reply.text.contains("Отложил"), reply.text)
            assertEquals(LocalDateTime.of(2026, 12, 19, 11, 0), harness.state.getValue(41).startLocal)
            assertEquals(parcel, harness.state.getValue(42))
        }

    @Test fun `reply to a deleted reminder reports unavailability before model inference`() =
        runBlocking {
            val case =
                objectJson(
                    """{"id":"deleted-delivery-reply","fixture":"trace_reply","input":"Перенеси на понедельник",
                    "reply_to":{"reminder_id":41,"occurrence_local":"2026-12-18T16:00"},"expect":{"calls":[]}}""",
                )
            val harness = EvalHarness(data(), case)
            val deleted = harness.state.getValue(41).copy(status = theseus.core.domain.reminder.ReminderStatus.DELETED)
            harness.state[41] = deleted
            val result = requireNotNull(harness.run(script()))
            assertTrue(result.text.contains("недоступно"), result.text)
            assertEquals(deleted, harness.state.getValue(41))
        }

    private fun traceHarness(nowLocal: String = "2026-12-18T18:00") =
        EvalHarness(
            data(),
            objectJson(
                """{"id":"trace-reply-test","fixture":"trace_reply","input":"пачки трейсов — в понедельник",
                    "context":{"now_local":"$nowLocal"},"expect":{"calls":[]}}""",
            ),
        )

    private val unusedSystem = SystemCore { _, _, _, _ -> error("Неожиданный вызов REST") }

    private fun batchModel(calls: List<ToolCall>): LlmClient =
        object : LlmClient {
            override suspend fun complete(request: LlmRequest): LlmResponse =
                LlmResponse(ChatMessage(Role.ASSISTANT, null, calls), "fake", null)
        }

    private fun script(vararg calls: ToolCall?): LlmClient =
        object : LlmClient {
            private val responses = calls.iterator()
            private val usage = theseus.agent.llm.LlmUsage(100, 10, costUsd = "0.001")

            override suspend fun complete(request: LlmRequest): LlmResponse {
                if (request.role == "summary") {
                    return LlmResponse(ChatMessage(Role.ASSISTANT, "Обсуждались трейсы и посылка."), "fake", usage)
                }
                val call = responses.next()
                return LlmResponse(ChatMessage(Role.ASSISTANT, null, listOfNotNull(call)), "fake", usage)
            }
        }

    @Test fun `reply changing only time preserves original date through agent and real core`() =
        runBlocking {
            val case =
                objectJson(
                    """{"id":"reply-date-regression","input":"измени время на 16.00",
                "context":{"now_local":"2026-11-20T21:00"},
                "reply_to":{"source":"agent_reply","reminder_id":1,"kind":"one_time","timezone":"Europe/Moscow"},
                "history":[{"role":"user","content":"напомни 30 ноября написать Вадиму про перенос приема в больнице"},
                {"role":"assistant","content":"Поставил: «написать Вадиму про перенос приема в больнице» — 30 ноября в 09:00."}],
                "expect":{"calls":[]}}""",
                )
            val harness = EvalHarness(data(), case)
            val created =
                harness.core.callTool(
                    1,
                    "create_reminder",
                    objectJson("""{"text":"написать Вадиму про перенос приема в больнице","when":{"date":"2026-11-30"}}"""),
                )
            assertFalse(created.isError, created.text)
            val llm =
                object : LlmClient {
                    override suspend fun complete(request: LlmRequest): LlmResponse {
                        assertTrue(
                            request.messages
                                .last()
                                .content!!
                                .contains("\"reminder_id\":1"),
                        )
                        return LlmResponse(
                            ChatMessage(
                                Role.ASSISTANT,
                                null,
                                listOf(ToolCall("update", "update_reminder", """{"reminder_id":1,"when":{"time":"16:00"}}""")),
                            ),
                            "fake",
                            null,
                        )
                    }
                }
            val reply = requireNotNull(harness.run(llm))
            assertTrue(reply.text.contains("30 ноября в 16:00"), reply.text)
            assertFalse(reply.text.contains("завтра"), reply.text)
            assertEquals(1, harness.state.size)
            assertEquals(LocalDateTime.of(2026, 11, 30, 16, 0), harness.state.getValue(1).startLocal)
        }

    @Test fun `text pricing reserves cache and rejects unknown charges`() {
        val rates = textPrice(objectJson("""{"prompt":"0.1","completion":"0.5","input_cache_write":"0.2","web_search":"10"}"""))
        assertEquals(0, rates.first.compareTo(BigDecimal("0.3")))
        assertEquals(0, rates.second.compareTo(BigDecimal("0.5")))
        assertThrows(IllegalArgumentException::class.java) { textPrice(objectJson("""{"new_charge":"1"}""")) }
    }

    @TempDir lateinit var temporary: Path

    private fun data() = EvalData(Path.of("..").toAbsolutePath().normalize())

    @Test fun `all fixture contexts initialize actual core without network`() {
        val data = data()
        assertEquals(151, data.cases.size)
        assertEquals(4, data.expenseFeedback.size)
        data.cases.forEach { EvalHarness(data, it) }
    }

    @Test fun `expense feedback checks both tool arguments and the actual amount question`() =
        runBlocking {
            val data = data()
            val args = """{"action":"purchase","purchases":[{"description":"пиво","payer":"Паша","people":["Оля","я","Паша"]}]}"""
            val call = ToolCall("p", "expense_intent", args)
            for (case in data.expenseFeedback) {
                val harness = EvalHarness(data, case)
                val response = harness.run(script(call))
                val matcher = EvalMatcher(harness.context)
                assertEquals("true", matcher.assess(case, listOf(call), response?.text, false)["automatic_pass"].toString())
                assertEquals("false", matcher.assess(case, listOf(call), "Уточни счёт", false)["automatic_pass"].toString())
            }
        }

    @Test fun `budget survives restart and unknown cost retains reserve`() {
        val file = temporary.resolve("budget.json")
        val first = EvalBudget(file, BigDecimal("5"))
        val id = first.reserve(BigDecimal("4"))
        first.settle(id, null)
        val resumed = EvalBudget(file, BigDecimal("5"))
        assertThrows(IllegalStateException::class.java) { resumed.reserve(BigDecimal("2")) }
        resumed.settle(id, BigDecimal("1"))
        resumed.reserve(BigDecimal("4"))
        assertTrue(Files.readString(file).contains(id))
    }

    @Test fun `absent null arrays and resolved dates use strict matchers`() {
        val matcher = EvalMatcher(data().context(data().cases.first()))
        assertTrue(matcher.matches(objectJson("{\"\$absent\":true}"), null))
        assertFalse(matcher.matches(JsonNull, null))
        assertFalse(matcher.matches(objectJson("{\"\$absent\":true}"), JsonNull))
        assertTrue(matcher.matches(Json.parseToJsonElement("[1,2]"), Json.parseToJsonElement("[2,1]")))
        assertFalse(matcher.matches(Json.parseToJsonElement("[1,1]"), Json.parseToJsonElement("[1,2]")))
        val target = objectJson("{\"\$resolves_to\":\"2026-11-02T10:05\"}")
        assertTrue(matcher.matches(target, objectJson("""{"after":{"minutes":5}}""")))
    }

    @Test fun `production pipeline creates reminder and keeps deletion behind confirmation`() =
        runBlocking {
            val data = data()
            for ((id, name, arguments) in listOf(
                Triple("once-01", "create_reminder", """{"text":"Духовка","when":{"after":{"minutes":5}}}"""),
                Triple("del-01", "delete_reminder", """{"reminder_id":14}"""),
            )) {
                val case = data.cases.single { it.string("id") == id }
                val harness = EvalHarness(data, case)
                val before = harness.state.toMap()
                val llm =
                    object : LlmClient {
                        override suspend fun complete(request: LlmRequest) =
                            LlmResponse(
                                ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("call", name, arguments))),
                                "fake",
                                null,
                            )
                    }
                val reply = harness.run(llm)
                assertFalse(reply?.text.isNullOrBlank())
                if (id == "del-01") {
                    assertEquals(before, harness.state)
                    assertTrue(reply!!.buttons.isNotEmpty())
                } else {
                    assertEquals(1, harness.state.size)
                }
            }
        }
}
