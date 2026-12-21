package theseus.agent.expense

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theseus.agent.core.CoreUser
import theseus.agent.dialog.DialogStore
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
            val flow = flow(FixtureCore(), InMemoryAgentStore())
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
            val people = click(main, "По участникам")
            val person = click(people, "Саша")
            val dates = click(main, "По датам")
            val final = click(main, "Финальный подсчёт")
            val heading = "Дача · Всего потрачено: 1 000 ₽"
            assertEquals("$heading\nСаша оплатил(а) всего: 700 ₽\n1. 10.07.2026 700 ₽ - Пляж", person.text)
            assertEquals(
                "$heading\n10.07.2026\n    Саша оплатил(а) 700 ₽ Пляж за Маша, Аня\n\n11.07.2026\n    Маша оплатил(а) 300 ₽ Еда за всех",
                dates.text,
            )
            assertFalse(main.text.contains("→"))
            assertTrue(final.text.contains("Маша → Саша · 350 ₽"))
            assertTrue(listOf(person, dates, final).all { it.buttons.isEmpty() })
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

    private inner class FixtureCore : SystemCore {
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
            val state = snapshot
            val response =
                when {
                    request.string("action") == "purchase_entry" ->
                        json(
                            """{"id":91,"kind":"purchase","date":"2026-07-12","description":"Пляж","payer":12,"total":144000,
                        "kopecks":144000,"category":7,"shares":[{"person":10},{"person":11}]}""",
                        )
                    request.string("action") == "report" ->
                        JsonObject(
                            state +
                                json(
                                    """{"purchases":[
                        {"id":2,"date":"2026-07-11","description":"Еда","payer":10,"total":30000,"shares":[{"person":10},{"person":11},{"person":12}]},
                        {"id":1,"date":"2026-07-10","description":"Пляж","payer":12,"total":70000,"shares":[{"person":10},{"person":11}]}
                        ]}""",
                                ),
                        )
                    request.string("action") == "purchase" && operationId != null -> JsonObject(state + json("""{"applied":[91]}"""))
                    request.string("action") == "snapshot" ->
                        JsonObject(
                            state + json("""{"transfers":[{"from":10,"to":12,"kopecks":35000}]}"""),
                        )
                    request.string("action") == "accounts" -> json("""{"accounts":[{"id":8,"name":"Дача"}]}""")
                    request.boolean("preview") -> json("""{"snapshot":$state,"after":[]}""")
                    else -> error("Неожиданный вызов")
                }
            return RestReply(200, response)
        }
    }
}

private fun json(value: String) = Json.parseToJsonElement(value).jsonObject
