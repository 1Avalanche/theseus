package theseus.agent.storage

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import theseus.agent.core.CoreClient
import theseus.agent.core.CoreUser
import theseus.agent.dialog.ListReference
import theseus.agent.expense.ExpenseFlow
import theseus.agent.llm.LlmClient
import theseus.agent.llm.LlmRequest
import theseus.agent.llm.Role
import theseus.agent.pipeline.MessageHandler
import theseus.agent.pipeline.ReplyRenderer
import theseus.agent.prompt.PromptBuilder
import theseus.agent.system.BotReply
import theseus.agent.system.Button
import theseus.agent.system.EventSnapshot
import theseus.agent.system.Incoming
import theseus.agent.system.Outgoing
import theseus.agent.system.OutgoingOperations
import theseus.agent.system.ReminderReplyLinks
import theseus.agent.system.ReplyPart
import theseus.agent.system.RestReply
import theseus.agent.system.SystemCore
import theseus.agent.system.ZoneProposal
import theseus.agent.system.finishWithParts
import theseus.agent.system.replyParts
import theseus.agent.texts.Texts
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AgentStoreIntegrationTest {
    @Test fun `expense amount continues after restarting the journal`() =
        runBlocking {
            val scenario = ExpenseAmountScenario(clock)
            store(pool()).use { scenario.start(it) }
            store(pool()).use { scenario.resume(it) }
        }

    @Test fun `expense screen survives restart beside reminder references and is erased with the owner`() =
        runTest {
            val now = clock.instant()
            val user = CoreUser(978, 9978, "active", "Маша", "female", "UTC")
            val event = "expense-screen-978"
            val oldKey = """expense:{"account":17}"""
            val endpoint =
                SystemCore { _, _, _, _ ->
                    RestReply(200, Json.parseToJsonElement("""{"accounts":[{"id":21,"name":"PRIVATE-SCREEN"}]}""").jsonObject)
                }
            store(pool()).use { journal ->
                val flow = ExpenseFlow(endpoint, journal, clock)
                val reply = flow.menu(user, event)
                journal.beginEvent(EventSnapshot(Incoming(event, user.chatId), user, null))
                val session = journal.dialogs.open(user.id, user.chatId, now)
                journal.dialogs.references(session.id, listOf(ListReference(42)))
                journal.dialogs.append(session.id, user.id, event, Role.ASSISTANT, reply.text, now)
                journal.finishWithParts(event, reply)
                flow.sent(user.id, user.chatId, 501, reply.parts.single().operationKey, event)
                flow.sent(user.id, user.chatId, 500, oldKey, null)
                assertFalse(requireNotNull(journal.findEvent(event)).delivered)
                journal.delivered(event)
            }
            val restarted = pool()
            store(restarted).use { journal ->
                val session = journal.dialogs.open(user.id, user.chatId, now)
                assertEquals(listOf(ListReference(42)), session.references)
                assertEquals(event, session.entries.single().eventId)
                val stored = requireNotNull(journal.findEvent(event))
                assertTrue(stored.delivered)
                val parts = journal.replyParts(event, requireNotNull(stored.reply))
                assertTrue(
                    parts
                        .single()
                        .operationKey
                        .orEmpty()
                        .startsWith("expense-v2:"),
                )
                val current = journal.eventOperations("expense-message:${user.chatId}:501").single().first
                assertEquals("/expense/link/v2", current.path)
                assertTrue(current.body.toString().contains("PRIVATE-SCREEN"))
                assertEquals(user.id, current.userId)
                val legacy = journal.eventOperations("expense-message:${user.chatId}:500").single().first
                assertEquals("/expense/link", legacy.path)
                assertEquals("17", legacy.body.getValue("account").toString())
                restarted.connection.use { connection ->
                    connection.prepareStatement("select row_to_json(o)::text from outgoing_operations o where user_id=?").use {
                        it.setLong(1, user.id)
                        it.executeQuery().use { rows ->
                            while (rows.next()) assertFalse(rows.getString(1).contains("PRIVATE-SCREEN"))
                        }
                    }
                }
                journal.eraseUser(user.id, user.chatId, emptyList())
                assertTrue(journal.eventOperations("expense-message:${user.chatId}:501").isEmpty())
                val erased = requireNotNull(journal.findEvent(event))
                assertEquals(null, erased.snapshot.user)
                assertEquals(0L, erased.snapshot.input.chatId)
                assertTrue(journal.replyParts(event, requireNotNull(erased.reply)).all { it.operationKey == null })
            }
        }

    @Test fun `domain expectation and Telegram link survive restart and erase with owner`() =
        runBlocking {
            val user = CoreUser(979, 9979, "active", "Маша", "female", "UTC")
            val eventId = "topic-expectation-979"
            val messageId = 501L
            val texts = Texts.load("texts/agent.properties")
            val core =
                object : CoreClient {
                    override suspend fun findUserByChat(chatId: Long) = user.takeIf { it.chatId == chatId }

                    override suspend fun listTools() = throw AssertionError("Не нужен запрос инструментов")

                    override suspend fun callTool(
                        userId: Long,
                        name: String,
                        arguments: JsonObject,
                    ) = throw AssertionError("Не нужен MCP")

                    override suspend fun callTool(
                        userId: Long,
                        name: String,
                        arguments: JsonObject,
                        operationId: UUID,
                        confirmation: JsonObject?,
                    ) = callTool(userId, name, arguments)
                }
            val llm =
                object : LlmClient {
                    override suspend fun complete(request: LlmRequest) = throw AssertionError("Не нужен запрос к модели")
                }
            val previews = mutableListOf<JsonObject>()
            val endpoint =
                SystemCore { _, _, body, operation ->
                    check(operation == null)
                    previews += requireNotNull(body)
                    val response =
                        """{"scope":"all","fingerprint":"fixture","accounts":[{"id":21,"name":"Дача"}]}"""
                    RestReply(200, Json.parseToJsonElement(response).jsonObject)
                }

            fun handler(journal: JdbcAgentStore) =
                MessageHandler(
                    core,
                    llm,
                    PromptBuilder.fromResources(texts),
                    ReplyRenderer(texts),
                    texts,
                    clock,
                    dialogs = journal.dialogs,
                    expenses = ExpenseFlow(endpoint, journal, clock),
                    store = journal,
                )
            store(pool()).use { journal ->
                val response = requireNotNull(handler(journal).handleReply(user.chatId, "удали все", eventId))
                assertEquals(texts.get("reply.clarify_topic"), response.text)
                journal.beginEvent(EventSnapshot(Incoming(eventId, user.chatId), user, null))
                journal.finishWithParts(eventId, response)
                val part = response.parts.single()
                ReminderReplyLinks(journal, journal.dialogs, clock).sent(eventId, user.chatId, messageId, part.reply, part.operationKey)
                journal.delivered(eventId)
            }
            val restarted = pool()
            val linkKey = "topic-message:${user.chatId}:$messageId"
            store(restarted).use { journal ->
                val link = journal.eventOperations(linkKey).single().first
                assertEquals(user.id, link.userId)
                assertEquals(
                    eventId,
                    link.body
                        .getValue("event")
                        .toString()
                        .trim('"'),
                )
                val preview = requireNotNull(handler(journal).handleReply(user.chatId, "счета", "answer-$eventId", messageId))
                assertTrue(preview.buttons.isNotEmpty(), preview.text)
                assertEquals("true", previews.single().getValue("preview").toString())
                restarted.connection.use { connection ->
                    connection.prepareStatement("select row_to_json(o)::text from outgoing_operations o where user_id=?").use {
                        it.setLong(1, user.id)
                        it.executeQuery().use { rows ->
                            while (rows.next()) {
                                assertFalse(rows.getString(1).contains("DELETE_ALL"))
                                assertFalse(rows.getString(1).contains("topic-v1:"))
                            }
                        }
                    }
                }
                journal.eraseUser(user.id, user.chatId, emptyList())
                assertTrue(journal.eventOperations(linkKey).isEmpty())
                val erased = requireNotNull(journal.findEvent(eventId))
                assertTrue(journal.replyParts(eventId, requireNotNull(erased.reply)).all { it.operationKey == null })
            }
        }

    @Test fun `expense confirmation resumes the committed request with the same UUID after restart`() =
        runTest {
            val user = CoreUser(977, 9977, "active", "Маша", "female", "UTC")
            val cardId = UUID.randomUUID()
            val payload =
                Json
                    .parseToJsonElement(
                        """{"mode":"confirm","at":"${clock.instant()}","request":{"action":"archive","account":1,"version":0}}""",
                    ).jsonObject
            val answer =
                Json
                    .parseToJsonElement(
                        """{"account":{"id":1,"name":"Дача","version":1,"archived_at":"${clock.instant()}"},
               "total":0,"count":0,"people":[],"transfers":[]}""",
                    ).jsonObject
            val sent = mutableListOf<UUID>()
            val endpoint =
                SystemCore { _, _, _, operation ->
                    sent += requireNotNull(operation)
                    if (sent.size == 1) throw java.io.IOException("Потерян ответ после коммита")
                    RestReply(200, answer)
                }
            val input = Incoming("archive-click", user.chatId, callback = "ex:y:$cardId")
            store(pool()).use { journal ->
                journal.beginOperation(
                    Outgoing(cardId, "expense-fixture:card", "EXPENSE_LOCAL", "/expense/card", payload, user.id),
                    RestReply(200, JsonObject(emptyMap())),
                )
                val flow = theseus.agent.expense.ExpenseFlow(endpoint, journal, clock)
                assertThrows<java.io.IOException> { flow.callback(input, user) }
            }
            store(pool()).use { journal ->
                OutgoingOperations(journal, endpoint).recover()
                assertEquals(1, sent.size)
                val flow = theseus.agent.expense.ExpenseFlow(endpoint, journal, clock)
                assertTrue(flow.callback(input, user).text.contains("Убрал счёт в архив."))
                assertEquals(2, sent.size)
                assertEquals(sent[0], sent[1])
                journal.eraseUser(user.id, user.chatId, emptyList())
                assertEquals(null, journal.findOperation(cardId))
                assertTrue(journal.eventOperations("expense:$cardId").isEmpty())
            }
        }

    @Test fun `reply parts persist separately and are erased with the user`() =
        runTest {
            val id = "mixed-reply"
            val user = CoreUser(990, 9990, "active", "Анна", "female", "UTC")
            val parts =
                listOf(
                    ReplyPart(BotReply("Создать ещё одно?", listOf(listOf(Button("Создать", "rem:yes:test"))))),
                    ReplyPart(BotReply("Сохранено"), "expense-v2:{}", "<b>Сохранено</b>"),
                )
            store(pool()).use { journal ->
                journal.beginEvent(EventSnapshot(Incoming(id, user.chatId), user, null, dialogue = true))
                val reply = BotReply(parts.joinToString("\n") { it.reply.text }, parts.flatMap { it.reply.buttons }, parts = parts)
                journal.finishWithParts(id, reply)
            }
            store(pool()).use { journal ->
                val snapshot = requireNotNull(journal.findEvent(id)?.reply)
                assertTrue(snapshot.parts.isEmpty())
                assertEquals(parts, journal.replyParts(id, snapshot))
                assertFalse(journal.pendingOperations().any { it.eventKey == "$id:reply-parts" })
                journal.eraseUser(user.id, user.chatId, emptyList())
                assertTrue(journal.eventOperations(id).isEmpty())
            }
        }

    @Test fun `legacy delete clears only completed user lists without a session or message link`() =
        runTest {
            val now = clock.instant()
            val items = listOf(theseus.agent.dialog.ListReference(42))
            store(pool()).use { journal ->
                val empty = JsonObject(emptyMap())

                suspend fun record(
                    path: String,
                    status: Int,
                ) {
                    val id = UUID.randomUUID()
                    journal.beginOperation(Outgoing(id, "legacy-$id", "POST", path, empty, null))
                    journal.finishOperation(id, RestReply(status, empty))
                }
                for (id in listOf(980L, 981L)) journal.dialogs.rememberReplyList(id, 812, items, now)
                record("/users/980/hard-delete", 200)
                record("/users/980/hard-delete/complete", 409)
                assertEquals(items, journal.dialogs.replyList(980, 812, now))
                record("/users/980/hard-delete/complete", 200)
                assertEquals(null, journal.dialogs.replyList(980, 812, now))
                assertEquals(items, journal.dialogs.replyList(981, 812, now))
            }
        }

    @Test fun `quoted list survives restart and expires independently of the session`() =
        runTest {
            val now = clock.instant()
            val expected = listOf(theseus.agent.dialog.ListReference(42, "2026-11-18T09:00"), theseus.agent.dialog.ListReference(17))
            store(pool()).use { it.dialogs.rememberReplyList(978, 812, expected, now) }
            store(pool()).use {
                assertEquals(expected, it.dialogs.replyList(978, 812, now))
                assertEquals(null, it.dialogs.replyList(99, 812, now))
                assertEquals(null, it.dialogs.replyList(978, 812, now.plusSeconds(31L * 86400)))
            }
        }

    @Test fun `completed reply view survives restart without a pending network operation`() =
        runTest {
            val id = UUID.randomUUID()
            val event = "reply-view-$id"
            val result = RestReply(200, Json.parseToJsonElement("""{"reply_text":"Завершено"}""").jsonObject)
            val operation = Outgoing(id, "$event:card", "REPLY_VIEW", "get_reminder", JsonObject(emptyMap()), 977)
            store(pool()).use { journal ->
                assertEquals(operation to result, journal.beginOperation(operation, result))
            }
            store(pool()).use { journal ->
                assertEquals(listOf(operation to result), journal.eventOperations(event))
                assertFalse(journal.pendingOperations().any { it.id == id })
            }
        }

    @Test fun `future dialog role stays stored while known history remains readable`() =
        runTest {
            val saved = pool()
            store(saved).use { journal ->
                val session = journal.dialogs.open(977, 9977, clock.instant())
                journal.dialogs.append(
                    session.id,
                    977,
                    "known-history-role",
                    theseus.agent.llm.Role.USER,
                    "Известная запись",
                    clock.instant(),
                )
                saved.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute("alter table dialog_messages drop constraint dialog_messages_role_check")
                        statement.execute(
                            """insert into dialog_messages(session_id,user_id,event_id,role,content,created_at)
                            values (${session.id},977,'future-history-role','FUTURE_ROLE','opaque-future-payload',now())""",
                        )
                    }
                }
                val resumed = journal.dialogs.open(977, 9977, clock.instant().plusSeconds(1))
                assertEquals(listOf("Известная запись"), resumed.entries.map { it.content })
                saved.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement
                            .executeQuery(
                                "select role || ':' || content from dialog_messages where event_id='future-history-role'",
                            ).use { row ->
                                assertTrue(row.next())
                                assertEquals("FUTURE_ROLE:opaque-future-payload", row.getString(1))
                            }
                        statement.execute("delete from dialog_messages where event_id='future-history-role'")
                        statement.execute(
                            "alter table dialog_messages add constraint dialog_messages_role_check check(role in ('USER','ASSISTANT'))",
                        )
                    }
                }
            }
        }

    @Test fun `sent reply targets survive restart remain user scoped expire and erase with user`() =
        runTest {
            val now = clock.instant()
            val target = theseus.agent.dialog.ReminderReplyTarget(17, "recurring", "Europe/Moscow")
            store(pool()).use { journal ->
                journal.dialogs.rememberReply(961, 500, target, now)
                journal.dialogs.rememberReply(962, 500, target.copy(reminderId = 18), now)
            }
            val saved = pool()
            store(saved).use { journal ->
                val dialogs = journal.dialogs
                assertEquals(target, dialogs.replyTarget(961, 500, now.plusSeconds(4 * 3600)))
                assertEquals(target.copy(reminderId = 18), dialogs.replyTarget(962, 500, now))
                assertEquals(null, dialogs.replyTarget(963, 500, now))
                dialogs.rememberReply(961, 500, target.copy(reminderId = 99), now.plusSeconds(60))
                assertEquals(target, dialogs.replyTarget(961, 500, now.plusSeconds(60)))
                val expired = now.plusSeconds(30L * 86400 + 1)
                assertEquals(null, dialogs.replyTarget(961, 500, expired))
                dialogs.cleanup(expired)
                saved.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("select count(*) from reminder_message_links where user_id in (961,962)").use { row ->
                            assertTrue(row.next())
                            assertEquals(0, row.getInt(1))
                        }
                    }
                }
                dialogs.rememberReply(961, 501, target, now)
                dialogs.rememberReply(962, 501, target.copy(reminderId = 18), now)
                journal.eraseUser(961, 9961, emptyList())
                assertEquals(null, dialogs.replyTarget(961, 501, now))
                assertEquals(target.copy(reminderId = 18), dialogs.replyTarget(962, 501, now))
            }
        }

    @Test fun `recovered outcome appends to original session once without opening a new session`() =
        runTest {
            store(pool()).use { journal ->
                val dialogs = journal.dialogs
                val session = dialogs.open(952, 9952, clock.instant())
                dialogs.append(session.id, 952, "recovered-dialog", theseus.agent.llm.Role.USER, "Перенеси", clock.instant())
                dialogs.completeEvent(952, "recovered-dialog", "Изменил", clock.instant().plusSeconds(1))
                dialogs.completeEvent(952, "recovered-dialog", "Не должен заменить", clock.instant().plusSeconds(2))
                val resumed = dialogs.open(952, 9952, clock.instant().plusSeconds(3))
                assertEquals(listOf("Перенеси", "Изменил"), resumed.entries.map { it.content })
                journal.eraseUser(952, 9952, emptyList())
            }
        }

    @Test fun `four hours keeps full history and a longer pause only carries nine texts then expands again`() =
        runTest {
            store(pool()).use { journal ->
                val dialogs = journal.dialogs
                val now = clock.instant()
                val session = dialogs.open(953, 9953, now)
                repeat(24) {
                    val role = if (it % 2 == 0) theseus.agent.llm.Role.USER else theseus.agent.llm.Role.ASSISTANT
                    dialogs.append(session.id, 953, "gap-$it", role, "text-$it", now)
                }
                val boundary = now.plusSeconds(14400)
                dialogs.cleanup(boundary)
                assertEquals(session.id, dialogs.open(953, 9953, boundary).id)
                val later = boundary.plusSeconds(14401)
                dialogs.cleanup(later)
                val resumed = dialogs.open(953, 9953, later)
                assertTrue(resumed.entries.isEmpty())
                assertEquals((15..23).map { "text-$it" }, resumed.priorText.map { it.content })
                dialogs.append(resumed.id, 953, "gap-24", theseus.agent.llm.Role.USER, "text-24", later)
                val warm = dialogs.open(953, 9953, later.plusSeconds(1))
                assertEquals((6..23).map { "text-$it" }, warm.priorText.map { it.content })
            }
        }

    @Test fun `history summary and reference survive restart expire independently and erase with user`() =
        runTest {
            val now = clock.instant()
            var sessionId = 0L
            store(pool()).use { journal ->
                val dialogs = journal.dialogs
                val session = dialogs.open(951, 9951, now)
                sessionId = session.id
                dialogs.append(session.id, 951, "dialog-first", theseus.agent.llm.Role.USER, "PRIVATE-HISTORY", now)
                dialogs.append(session.id, 951, "dialog-first", theseus.agent.llm.Role.USER, "DUPLICATE", now)
                val saved = dialogs.open(951, 9951, now.plusSeconds(1))
                assertEquals(1, saved.entries.size)
                dialogs.summarize(session.id, "PRIVATE-SUMMARY", saved.entries.single().id)
                dialogs.references(session.id, listOf(theseus.agent.dialog.ListReference(42, "2026-11-13T09:00")))
            }
            val secondPool = pool()
            store(secondPool).use { journal ->
                val dialogs = journal.dialogs
                val resumed = dialogs.open(951, 9951, now.plusSeconds(2))
                assertEquals(sessionId, resumed.id)
                assertEquals("PRIVATE-SUMMARY", resumed.summary)
                assertTrue(resumed.entries.isEmpty())
                assertEquals(42L, resumed.references.single().reminderId)
                secondPool.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("select summary from dialog_sessions where user_id=951").use { row ->
                            assertTrue(row.next())
                            assertFalse(row.getString(1).contains("PRIVATE-SUMMARY"))
                        }
                        statement.executeQuery("select content from dialog_messages where user_id=951").use { row ->
                            assertTrue(row.next())
                            assertFalse(row.getString(1).contains("PRIVATE-HISTORY"))
                        }
                    }
                }
                val next = dialogs.open(951, 9951, now.plusSeconds(4 * 3600 + 3))
                assertTrue(next.id != sessionId)
                assertEquals(null, next.summary)
                assertTrue(next.references.isEmpty())
                dialogs.cleanup(now.plusSeconds(30L * 86400 + 3))
                secondPool.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("select count(*) from dialog_messages where user_id=951").use { row ->
                            assertTrue(row.next())
                            assertEquals(0, row.getInt(1))
                        }
                        statement.executeQuery("select summary from dialog_sessions where id=$sessionId").use { row ->
                            assertTrue(row.next())
                            assertFalse(row.getString(1).isNullOrBlank())
                        }
                    }
                }
                dialogs.cleanup(now.plusSeconds(31L * 86400))
                assertTrue(dialogs.open(951, 9951, now.plusSeconds(31L * 86400)).summary == null)
                journal.eraseUser(951, 9951, emptyList())
                secondPool.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("select count(*) from dialog_sessions where user_id=951").use { row ->
                            assertTrue(row.next())
                            assertEquals(0, row.getInt(1))
                        }
                    }
                }
            }
        }

    @Test
    fun `confirmation metadata and fixed execution key survive restart and user erasure`() =
        runTest {
            val id = UUID.randomUUID()
            val executionId = UUID.randomUUID()
            val body =
                Json
                    .parseToJsonElement(
                        """{"name":"delete_reminder","operation_id":"$executionId","arguments":{"reminder_id":42},
                "confirmation":{"fingerprint":"PRIVATE-CARD","created_at":"2026-11-12T10:00:00Z"}}""",
                    ).jsonObject
            val outgoing = Outgoing(id, "confirmation-index:card", "CONFIRM", "delete_reminder", body, 777)
            store(pool()).use { it.beginOperation(outgoing) }
            val secondPool = pool()
            store(secondPool).use { journal ->
                assertEquals(outgoing, journal.findOperation(id)!!.first)
                assertEquals(1, journal.eventOperations("confirmation-index").size)
                secondPool.connection.use { connection ->
                    connection.prepareStatement("select operation_id,expires_at-created_at from pending_actions where id=?").use {
                        it.setObject(1, id)
                        it.executeQuery().use { row ->
                            assertTrue(row.next())
                            assertEquals(executionId, row.getObject(1, UUID::class.java))
                            assertEquals("01:00:00", row.getString(2))
                        }
                    }
                }
                journal.finishOperation(
                    id,
                    RestReply(
                        200,
                        Json.parseToJsonElement("""{"text":"Оставил как есть.","resolution":"CANCELLED"}""").jsonObject,
                    ),
                )
                assertEquals(
                    "CANCELLED",
                    journal
                        .findOperation(id)!!
                        .second!!
                        .body["resolution"]!!
                        .toString()
                        .trim('"'),
                )
                journal.eraseUser(777, 777, emptyList())
                assertEquals(null, journal.findOperation(id))
                secondPool.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        statement.executeQuery("select count(*) from pending_actions where user_id=777").use { row ->
                            assertTrue(row.next())
                            assertEquals(0, row.getInt(1))
                        }
                    }
                }
            }
        }

    private val postgres = PostgreSQLContainer("postgres:17-alpine")
    private val clock = Clock.fixed(Instant.parse("2026-11-12T10:00:00Z"), ZoneOffset.UTC)
    private val key = "ab".repeat(32)

    @BeforeAll fun start() {
        postgres.start()
    }

    @AfterAll fun stop() {
        postgres.stop()
    }

    private fun pool() =
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = postgres.jdbcUrl
                username = postgres.username
                password = postgres.password
                schema = "agent"
                maximumPoolSize = 2
            },
        )

    private fun store(pool: HikariDataSource) = JdbcAgentStore(pool, JournalCipher(key), clock).also { it.migrate() }

    @Test fun `erase removes payloads and linked admin caches while hashes survive restart`() =
        runTest {
            val target = CoreUser(701, 7701, "active", "ERASE-PRIVATE", "female", "UTC")
            val snapshot = EventSnapshot(Incoming("erase-start", 7701, "/start ERASE-CODE"), null, null)
            val activation =
                Outgoing(
                    UUID.randomUUID(),
                    "erase-start:activate",
                    "POST",
                    "/users/activate",
                    Json.parseToJsonElement("""{"chat_id":7701,"invite_code":"ERASE-CODE"}""").jsonObject,
                    null,
                )
            val saved = pool()
            store(saved).use { journal ->
                journal.beginEvent(snapshot)
                journal.beginEvent(EventSnapshot(Incoming("erase-profile", 7701, "ERASE-PRIVATE"), target, null))
                journal.beginEvent(
                    EventSnapshot(Incoming("erase-owner-list", 1, "/users@test_bot\nignored"), target.copy(id = 1, chatId = 1), null),
                )
                journal.finishEvent("erase-owner-list", BotReply("ERASE-PRIVATE"))
                journal.beginEvent(EventSnapshot(Incoming("keep-other", 8801, "KEEP-PRIVATE"), target.copy(id = 801, chatId = 8801), null))
                journal.propose(701, ZoneProposal("proposal", "UTC"))
                journal.beginOperation(activation)
                journal.beginOperation(
                    Outgoing(
                        UUID.randomUUID(),
                        "erase-usage",
                        "POST",
                        "/usage",
                        Json.parseToJsonElement("""{"user_id":701}""").jsonObject,
                        null,
                    ),
                )
                journal.beginEvent(EventSnapshot(Incoming("erase-invite", 1, "/invite female ERASE-LABEL"), null, null))
                val inviteOp = Outgoing(UUID.randomUUID(), "erase-invite:admin", "POST", "/invites", JsonObject(emptyMap()), null)
                journal.beginOperation(inviteOp)
                journal.finishOperation(
                    inviteOp.id,
                    RestReply(201, Json.parseToJsonElement("""{"id":123,"code":"ERASE-CODE"}""").jsonObject),
                )
                journal.eraseUser(701, 7701, listOf(123))
                assertEquals(null, journal.proposal(701))
                assertTrue(journal.findEvent("erase-start")!!.delivered)
                assertTrue(journal.findEvent("erase-owner-list")!!.delivered)
                assertTrue(journal.findEvent("erase-invite")!!.delivered)
                assertEquals(
                    "KEEP-PRIVATE",
                    journal
                        .findEvent("keep-other")!!
                        .snapshot.input.text,
                )
                assertTrue(journal.pendingOperations().none { it.eventKey.startsWith("erase-") })
                saved.connection.use { connection ->
                    connection.prepareStatement("select count(*) from incoming_events where chat_id=7701 or user_id=701").use {
                        it.executeQuery().use { row ->
                            row.next()
                            assertEquals(0, row.getInt(1))
                        }
                    }
                    connection.prepareStatement("select key_hash from erased_journal").use {
                        it.executeQuery().use { row -> while (row.next()) assertTrue(row.getString(1).matches(Regex("[0-9a-f]{64}"))) }
                    }
                }
            }
            store(pool()).use { journal ->
                assertTrue(journal.beginEvent(snapshot).delivered)
                assertEquals(410, journal.beginOperation(activation).second!!.status)
                assertTrue(journal.pendingEvents().none { it.snapshot.input.chatId == 7701L })
            }
        }

    @Test fun `restart reuses key and original secret request after core committed but response was lost`() =
        runTest {
            val body = Json.parseToJsonElement("""{"chat_id":7,"invite_code":"SECRET-PRIVATE-CODE"}""").jsonObject
            val responses = mutableMapOf<UUID, RestReply>()
            val keys = mutableListOf<UUID>()
            var first = true
            val core =
                SystemCore { _, _, request, id ->
                    keys += requireNotNull(id)
                    assertEquals(body, request)
                    val response = responses.getOrPut(id) { RestReply(201, Json.parseToJsonElement("""{"user_id":7}""").jsonObject) }
                    if (first) {
                        first = false
                        error("Ответ потерян после коммита")
                    }
                    response
                }
            val firstPool = pool()
            store(firstPool).use { journal ->
                assertThrows<IllegalStateException> {
                    OutgoingOperations(
                        journal,
                        core,
                    ).perform("activation", "POST", "/users/activate", body)
                }
                firstPool.connection.use { connection ->
                    connection.prepareStatement("select request_encrypted from outgoing_operations where event_key='activation'").use {
                        it.executeQuery().use { row ->
                            assertTrue(row.next())
                            assertFalse(row.getString(1).contains("SECRET-PRIVATE-CODE"))
                        }
                    }
                }
            }
            store(pool()).use { journal ->
                OutgoingOperations(journal, core).recover()
                val result =
                    OutgoingOperations(
                        journal,
                        core,
                    ).perform("activation", "POST", "/users/activate", Json.parseToJsonElement("{}").jsonObject)
                assertEquals(201, result.status)
                assertEquals(1, keys.toSet().size)
                assertEquals(1, responses.size)
                assertTrue(journal.pendingOperations().isEmpty())
            }
        }

    @Test fun `event profile proposal and encrypted reply survive separate connections and acknowledgement`() =
        runTest {
            val snapshot =
                EventSnapshot(Incoming("name-event", 55, "PRIVATE-NAME"), CoreUser(55, 55, "onboarding", null, "female", null), null)
            store(pool()).use { journal ->
                journal.beginEvent(snapshot)
                journal.propose(55, ZoneProposal("proposal", "Europe/Berlin"))
                journal.finishEvent("name-event", BotReply("PRIVATE-REPLY"))
            }
            val secondPool = pool()
            store(secondPool).use { journal ->
                val event = journal.findEvent("name-event")!!
                assertEquals(snapshot, event.snapshot)
                assertEquals("PRIVATE-REPLY", event.reply?.text)
                assertEquals(ZoneProposal("proposal", "Europe/Berlin"), journal.proposal(55))
                secondPool.connection.use { connection ->
                    connection.prepareStatement("select payload_encrypted,reply_encrypted from incoming_events where id='name-event'").use {
                        it.executeQuery().use { row ->
                            assertTrue(row.next())
                            assertFalse(row.getString(1).contains("PRIVATE-NAME"))
                            assertFalse(row.getString(2).contains("PRIVATE-REPLY"))
                        }
                    }
                }
                journal.delivered("name-event")
                assertTrue(journal.findEvent("name-event")!!.delivered)
                assertTrue(journal.pendingEvents().none { it.snapshot.input.id == "name-event" })
            }
        }
}
