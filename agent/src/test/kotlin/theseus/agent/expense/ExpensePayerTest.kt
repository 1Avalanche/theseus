package theseus.agent.expense

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import theseus.agent.core.CoreUser
import theseus.agent.system.InMemoryAgentStore
import theseus.agent.system.RestReply
import theseus.agent.system.SystemCore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class ExpensePayerTest {
    @Test
    fun `missing payer resumes the same purchase from the linked question`() =
        runTest {
            val now = Instant.parse("2026-07-12T10:00:00Z")
            val user = CoreUser(7, 42, "active", "Маша", "female", "Europe/Moscow")
            val snapshot =
                """{"account":{"id":8,"name":"Дача","version":1,"timezone":"Europe/Moscow"},
                    "people":[{"id":11,"name":"Аня","active":true},{"id":12,"name":"Саша","active":true}]}"""
            val requests = mutableListOf<JsonObject>()
            val core =
                SystemCore { _, _, body, operation ->
                    assertNull(operation)
                    val request = requireNotNull(body).also(requests::add)
                    val payload = if (request.boolean("preview")) """{"snapshot":$snapshot}""" else snapshot
                    RestReply(200, Json.parseToJsonElement(payload).jsonObject)
                }
            val flow = ExpenseFlow(core, InMemoryAgentStore(), Clock.fixed(now, ZoneOffset.UTC))
            val raw =
                """{"action":"purchase","account":"Дача",
                   "purchases":[{"description":"такси","amount":"600","people":["Аня","Саша"]}]}"""
            val question = flow.intent(user, "ask-payer", raw, ExpenseLink(account = 8L), now)
            assertEquals("Кто заплатил за «такси»?", question.text)
            assertTrue(requests.none { it.boolean("preview") })
            flow.sent(user.id, user.chatId, 501, question.parts.single().operationKey)
            val pending = flow.link(user, 501)
            assertNull(flow.continueDraft(user, "unknown", "Олег", pending))
            val preview = requireNotNull(flow.continueDraft(user, "payer-answer", "Аня", pending))
            assertTrue(preview.buttons.isNotEmpty())
            val purchase = requests.single { it.boolean("preview") }.rows("purchases").single()
            assertEquals(11L, purchase.number("payer"))
            assertEquals(60000L, purchase.number("kopecks"))
            assertEquals("[11,12]", purchase["people"].toString())
        }
}
