package theseus.core.adapters.db

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.postgresql.PostgreSQLContainer
import theseus.core.adapters.expense.ExpenseApi
import theseus.core.application.ExpenseArchivePosition
import theseus.core.application.ExpenseDeletionScope
import theseus.core.application.ExpenseRevision
import theseus.core.application.NewExpenseAccount
import theseus.core.application.NewExpensePurchase
import theseus.core.application.NewExpenseRepayment
import theseus.core.application.NotifyResult
import theseus.core.application.OperationReply
import theseus.core.application.OperationRequest
import theseus.core.application.expense.ExpenseReviewRef
import theseus.core.application.expense.ExpenseService
import theseus.core.application.expense.expenseReviewDue
import theseus.core.config.DatabaseConfig
import theseus.core.domain.DomainException
import theseus.core.domain.ErrorCode
import theseus.core.domain.expense.AmountBasis
import theseus.core.domain.expense.ExpenseAccount
import theseus.core.domain.expense.ExpenseLedger
import theseus.core.domain.expense.ExpenseShare
import theseus.core.domain.expense.PurchaseAmount
import theseus.core.domain.user.Gender
import theseus.core.domain.user.User
import theseus.core.domain.user.UserStatus
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.UUID

@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExpenseRepositoryIntegrationTest {
    private val postgres = PostgreSQLContainer("postgres:17-alpine")
    private lateinit var db: CoreDatabase
    private lateinit var users: ExposedUserRepository
    private lateinit var expenses: ExposedExpenseRepository
    private lateinit var legacyOwner: User
    private val now = Instant.parse("2026-12-19T10:00:00Z")
    private val date = LocalDate.of(2026, 12, 19)
    private val zone = ZoneId.of("Asia/Yekaterinburg")

    @BeforeAll
    fun start() {
        postgres.start()
        db = CoreDatabase.connect(DatabaseConfig(postgres.jdbcUrl, postgres.username, postgres.password, poolSize = 5))
        users = ExposedUserRepository(db)
        expenses = ExposedExpenseRepository(db, Clock.fixed(now, ZoneOffset.UTC))
        Flyway
            .configure()
            .dataSource(db.dataSource())
            .schemas("core")
            .defaultSchema("core")
            .locations("classpath:db/migration/core")
            .target("4")
            .load()
            .migrate()
        legacyOwner = runBlocking { owner(8000) }
        execute(
            """insert into reminders(user_id,text,timezone,start_local,status,next_fire_at,created_at,updated_at)
               values (?,'Пилот','Asia/Yekaterinburg','2026-12-21 09:00','ACTIVE','2026-12-21 04:00Z',?,?)""",
            legacyOwner.id,
            now.atOffset(java.time.ZoneOffset.UTC),
            now.atOffset(java.time.ZoneOffset.UTC),
        )
        db.migrate()
    }

    @AfterAll
    fun stop() {
        db.close()
        postgres.stop()
    }

    @Test
    fun `migrates existing pilot data and stores a complete account snapshot`() =
        runBlocking {
            assertEquals(legacyOwner, users.findById(legacyOwner.id))
            assertEquals("Пилот", ExposedReminderRepository(db).list(legacyOwner.id).single().text)
            val created = create(legacyOwner.id)
            val (masha, anya, sasha) = created.participants
            assertEquals(zone, created.account.zone)
            assertEquals(masha.id, created.account.ownerParticipantId)

            val category = expenses.addCategory(legacyOwner.id, created.account.revision(), "Транспорт")
            val purchases =
                expenses.addPurchases(
                    legacyOwner.id,
                    ExpenseRevision(created.account.id, 1),
                    listOf(
                        purchase(created, 100).copy(categoryId = category.id),
                        purchase(created, 1).copy(date = date.minusDays(1)),
                    ),
                )
            val repayment =
                expenses.addRepayment(
                    legacyOwner.id,
                    ExpenseRevision(created.account.id, 2),
                    NewExpenseRepayment(date, anya.id, masha.id, 5),
                )
            val found = ledger(legacyOwner.id, created.account.id)
            assertEquals(purchases, found.purchases)
            assertEquals(
                listOf(ExpenseShare(masha.id, 1), ExpenseShare(anya.id, 0), ExpenseShare(sasha.id, 0)),
                found.purchases.last().shares,
            )
            assertEquals(listOf(repayment), found.repayments)
            assertEquals(listOf(category), found.categories)
            assertEquals(101L, found.summarize().purchases.kopecks)
            assertEquals(3L, found.account.version)
        }

    @Test
    fun `owner lock enforces three open accounts and the archive remains pageable`() =
        runBlocking {
            val userId = owner(8001).id
            val attempts =
                List(4) { async { runCatching { create(userId) } } }.awaitAll()
            val active = attempts.mapNotNull { it.getOrNull()?.account }
            assertEquals(3, active.size)
            assertEquals(ErrorCode.INVALID_ARGUMENTS, (attempts.single { it.isFailure }.exceptionOrNull() as DomainException).error)

            val archived = mutableListOf(expenses.archive(userId, active.first().revision(), now))
            assertEquals(2, expenses.listActive(userId).size)
            val reopened = expenses.reopen(userId, archived.single().revision())
            archived[0] = expenses.archive(userId, reopened.revision(), now)
            repeat(4) {
                val next = create(userId).account
                assertError(ErrorCode.INVALID_ARGUMENTS) { expenses.reopen(userId, archived.first().revision()) }
                archived += expenses.archive(userId, next.revision(), now)
            }
            val first = expenses.listArchive(userId, null, 2)
            val second = expenses.listArchive(userId, first.last().archivePosition(), 2)
            val last = expenses.listArchive(userId, second.last().archivePosition(), 2)
            assertEquals(archived.sortedByDescending { it.id }, first + second + last)
            assertTrue(expenses.listArchive(userId, last.single().archivePosition(), 2).isEmpty())
            assertEquals(archived.first(), ledger(userId, archived.first().id).account)
        }

    @Test
    fun `group addition binds owner once and exposes names in dialog context`() =
        runBlocking {
            val userId = owner(8989).id
            val account = expenses.create(userId, NewExpenseAccount("Пример", emptyList()), now).account
            val names = listOf("Настя", "Маша", "Аня")
            val members = expenses.addParticipants(userId, account.revision(), names, 0)
            val saved = ledger(userId, account.id).account
            assertEquals(1L, saved.version)
            assertEquals(members.first().id, saved.ownerParticipantId)
            val context = expenses.dialogContext(userId).single()
            assertEquals(names, context.people)
            assertEquals("Настя", context.owner)
            assertError(ErrorCode.INVALID_ARGUMENTS) { expenses.addParticipants(userId, saved.revision(), names, 1) }
            assertError(ErrorCode.INVALID_ARGUMENTS) { expenses.addParticipants(userId, saved.revision(), List(28) { "А" }, null) }
            assertEquals(members, ledger(userId, account.id).participants)
        }

    @Test
    fun `a returning participant keeps the same id and a place at thirty`() =
        runBlocking {
            val userId = owner(8002).id
            val draft = NewExpenseAccount("Поездка", List(29) { "Участник $it" })
            assertError(ErrorCode.INVALID_ARGUMENTS) {
                expenses.create(
                    userId,
                    draft.copy(
                        participants =
                            draft.participants + listOf("А", "Б"),
                    ),
                    now,
                )
            }
            val created = expenses.create(userId, draft, now)
            val revision = created.account.revision()
            val thirtieth = expenses.addParticipant(userId, revision, "Ещё участник")
            assertError(ErrorCode.CONFIRMATION_STALE) { expenses.addParticipant(userId, revision, "Устаревший состав") }
            val left = expenses.setParticipantActive(userId, revision.copy(version = 1), thirtieth.id, false)
            assertFalse(left.active)
            assertError(ErrorCode.INVALID_ARGUMENTS) { expenses.addParticipant(userId, revision.copy(version = 2), "Тридцать первый") }
            assertEquals(thirtieth, expenses.setParticipantActive(userId, revision.copy(version = 2), thirtieth.id, true))
            val found = ledger(userId, created.account.id)
            assertEquals(30, found.participants.size)
            assertEquals(thirtieth, found.participants.last())
            assertEquals(now, found.account.membersChangedAt)
        }

    @Test
    fun `zero purchase is stored with its participants and leaves balances unchanged`() =
        runBlocking {
            val userId = owner(8067).id
            val created = create(userId)
            expenses.addPurchases(userId, created.account.revision(), listOf(purchase(created, 0)))

            val stored = ledger(userId, created.account.id)
            val entry = stored.purchases.single()
            assertEquals(0L, entry.totalKopecks)
            assertEquals(created.participants.map { it.id }, entry.shares.map { it.participantId })
            assertTrue(entry.shares.all { it.kopecks == 0L })
            assertTrue(stored.summarize().byParticipant.all { it.balance == 0L })
        }

    @Test
    fun `invalid second purchase or overflow rolls back an entire batch and its version`() =
        runBlocking {
            val userId = owner(8003).id
            val created = create(userId)
            val other = create(userId)
            val valid = purchase(created, 10)
            val foreign = valid.copy(participantIds = listOf(other.participants.first().id))
            assertError(ErrorCode.INVALID_ARGUMENTS) {
                expenses.addPurchases(userId, created.account.revision(), listOf(valid, foreign))
            }
            assertEquals(created, ledger(userId, created.account.id))
            assertError(ErrorCode.INVALID_ARGUMENTS) {
                expenses.addPurchases(userId, created.account.revision(), listOf(valid, purchase(created, Long.MAX_VALUE)))
            }
            assertEquals(created, ledger(userId, created.account.id))
            assertEquals(2, expenses.addPurchases(userId, created.account.revision(), listOf(valid, valid)).size)
            val stored = ledger(userId, created.account.id)
            assertEquals(2, stored.purchases.size)
            assertEquals(1L, stored.account.version)
        }

    @Test
    fun `expense writes roll back with the surrounding operation`() =
        runBlocking {
            val userId = owner(8009).id
            val created = create(userId)
            val operations = DatabaseOperations(db)
            val request = OperationRequest(UUID.randomUUID(), "agent", "expense_test", "test", userId)
            assertError(ErrorCode.INVALID_STATE) {
                operations.execute(request, now, authorize = {}) {
                    expenses.addPurchases(userId, created.account.revision(), listOf(purchase(created, 100)))
                    throw DomainException(ErrorCode.INVALID_STATE)
                }
            }
            assertEquals(created, ledger(userId, created.account.id))
            val receipt =
                operations.execute(request, now, authorize = {}) {
                    expenses.addPurchases(userId, created.account.revision(), listOf(purchase(created, 100)))
                    OperationReply(201, "{}")
                }
            val replay = operations.execute(request, now, authorize = {}) { error("Запись уже выполнена") }
            assertEquals(receipt, replay)
            assertEquals(1, ledger(userId, created.account.id).purchases.size)
        }

    @Test
    fun `archiving and saving the same revision cannot both succeed`() =
        runBlocking {
            val userId = owner(8004).id
            val created = create(userId)
            val revision = created.account.revision()
            val save = async { runCatching { expenses.addPurchases(userId, revision, listOf(purchase(created, 100))) } }
            val archive = async { runCatching { expenses.archive(userId, revision, now) } }
            val saved = save.await()
            val archived = archive.await()
            assertTrue(saved.isSuccess xor archived.isSuccess)
            val failed = saved.exceptionOrNull() ?: archived.exceptionOrNull()
            assertEquals(ErrorCode.CONFIRMATION_STALE, (failed as DomainException).error)
            val found = ledger(userId, created.account.id)
            assertEquals(1L, found.account.version)
            assertEquals(saved.isSuccess, found.account.isActive)
            assertEquals(if (saved.isSuccess) 1 else 0, found.purchases.size)
            val state = if (found.account.isActive) expenses.archive(userId, found.account.revision(), now) else found.account
            assertError(ErrorCode.INVALID_STATE) { expenses.addPurchases(userId, state.revision(), listOf(purchase(created, 100))) }
        }

    @Test
    fun `repository and composite foreign keys isolate accounts and owners`() =
        runBlocking {
            val userId = owner(8005).id
            val outsiderId = owner(8006).id
            val created = create(userId)
            val other = create(outsiderId)
            assertNull(expenses.find(outsiderId, created.account.id))
            assertError(ErrorCode.NOT_FOUND) { expenses.archive(outsiderId, created.account.revision(), now) }

            assertForeignKey {
                execute(
                    """insert into expense_purchases(user_id,account_id,occurred_on,description,payer_id,amount_basis,amount_kopecks)
                       values (?,?,?,'Покупка',?,'TOTAL',1)""",
                    userId,
                    created.account.id,
                    date,
                    other.participants.first().id,
                )
            }
            val saved = expenses.addPurchases(userId, created.account.revision(), listOf(purchase(created, 1))).single()
            assertForeignKey {
                execute(
                    "insert into expense_shares(user_id,account_id,purchase_id,participant_id,kopecks) values (?,?,?,?,0)",
                    userId,
                    created.account.id,
                    saved.id,
                    other.participants.first().id,
                )
            }
            assertEquals(
                created.participants.size,
                ledger(userId, created.account.id)
                    .purchases
                    .single()
                    .shares.size,
            )
        }

    @Test
    fun `existing user erasure cascades to expense history while foreign accounts survive`() =
        runBlocking {
            val toErase = owner(8007)
            val survivor = owner(8008)
            val created = create(toErase.id)
            val keep = create(survivor.id)
            val category = expenses.addCategory(toErase.id, created.account.revision(), "Еда")
            expenses.addPurchases(
                toErase.id,
                ExpenseRevision(created.account.id, 1),
                listOf(purchase(created, 100).copy(categoryId = category.id)),
            )
            expenses.addRepayment(
                toErase.id,
                ExpenseRevision(created.account.id, 2),
                NewExpenseRepayment(date, created.participants[0].id, created.participants[1].id, 1),
            )
            expenses.archive(toErase.id, ExpenseRevision(created.account.id, 3), now)
            users.saveUser(toErase.copy(status = UserStatus.REVOKED), now)
            assertError(ErrorCode.USER_INACTIVE) { expenses.find(toErase.id, created.account.id) }

            users.eraseUser(toErase.id)

            listOf("accounts", "participants", "categories", "purchases", "shares", "repayments", "monthly_reviews").forEach { table ->
                val count =
                    db.dataSource().connection.use { connection ->
                        connection.prepareStatement("select count(*) from expense_$table where user_id=?").use { statement ->
                            statement.setLong(1, toErase.id)
                            statement.executeQuery().use { rows ->
                                rows.next()
                                rows.getInt(1)
                            }
                        }
                    }
                assertEquals(0, count, table)
            }
            assertEquals(keep, ledger(survivor.id, keep.account.id))
        }

    @Test
    fun `an overdue monthly question is retried once while active and a repeated answer is harmless`() =
        runBlocking {
            val owner = owner(8010)
            val account = create(owner.id).account
            val beforeDue = create(owner.id).account
            val repo = ExpenseReviewStore(db)
            val ref = ExpenseReviewRef(owner.id, account.id)
            val closed = ExpenseReviewRef(owner.id, beforeDue.id)
            val due = expenseReviewDue(account)
            expenses.archive(owner.id, beforeDue.revision(), now)
            assertFalse(ref in repo.due(due.minusSeconds(1)))
            assertFalse(closed in repo.due(due))
            users.saveUser(owner.copy(status = UserStatus.REVOKED), now)
            assertFalse(ref in repo.due(due))
            users.saveUser(owner, now)

            var attempts = 0
            val recovered = ExpenseReviewStore(db)
            val late = due.plusSeconds(600)
            assertTrue(ref in recovered.due(late))
            recovered.deliver(ref, late) { _, _ ->
                attempts++
                NotifyResult.Failed("temporary", permanent = false)
            }
            assertTrue(ref in recovered.due(late))
            recovered.deliver(ref, late) { chat, current ->
                attempts++
                assertEquals(owner.chatId, chat)
                assertEquals(account, current)
                NotifyResult.Sent(77)
            }
            recovered.deliver(ref, late) { _, _ -> error("Повтор уже доставленной карточки") }
            assertEquals(2, attempts)
            assertTrue(recovered.pending(ref))
            assertTrue(ledger(owner.id, account.id).account.isActive)
            assertTrue(recovered.keep(ref, late))
            assertFalse(recovered.keep(ref, late))
            assertEquals(1L, ledger(owner.id, account.id).account.version)
            assertFalse(recovered.pending(ref))
        }

    @Test
    fun `initial purchases commit with participants and roll back together on invalid references`() =
        testApplication {
            val owner = owner(8977)
            val clock = Clock.fixed(now, ZoneOffset.UTC)
            val api = ExpenseApi(ExpenseService(expenses, clock), DatabaseOperations(db), clock)
            application { routing { api.install(this) } }

            suspend fun send(
                body: String,
                key: UUID? = null,
            ): Pair<Int, JsonObject> {
                val response =
                    client.post("/internal/v1/expenses/${owner.id}") {
                        contentType(ContentType.Application.Json)
                        key?.let { header("Idempotency-Key", it.toString()) }
                        setBody(body)
                    }
                return response.status.value to Json.parseToJsonElement(response.bodyAsText()).jsonObject
            }
            val create = """{"action":"create","name":"Командировка","names":["Настя","Витя","Ира"],"confirmed_at":"$now",
                "initial_purchases":[
                {"date":"$date","description":"уборка","payer":-1,"kopecks":210000,"people":[-1,-2,-3]},
                {"date":"$date","description":"пиво","payer":-2,"kopecks":320000,"people":[-1,-2,-3]},
                {"date":"$date","description":"такси","payer":-3,"kopecks":200500,"people":[-1,-2,-3]}]}"""
            val preview = send(create.dropLast(1) + ""","preview":true}""")
            assertEquals(
                "730500",
                preview.second
                    .getValue("batch_total")
                    .jsonPrimitive.content,
            )
            assertTrue(expenses.listActive(owner.id).isEmpty())
            assertEquals(400, send(create.replace("-3", "-4"), UUID.randomUUID()).first)
            assertTrue(expenses.listActive(owner.id).isEmpty())
            val key = UUID.randomUUID()
            val receipt = send(create, key)
            assertEquals(200, receipt.first)
            assertEquals(receipt, send(create, key))
            val id = expenses.listActive(owner.id).single().id
            val state = ledger(owner.id, id)
            assertEquals(state.participants.map { it.id }, state.purchases.sortedBy { it.id }.map { it.payerId })
            assertTrue(state.purchases.all { it.shares.size == 3 })
            val add = """{"action":"add_person","account":$id,"version":${state.account.version},"names":["Саша"],
                "confirmed_at":"$now","initial_purchases":[{"date":"$date","description":"ужин","payer":-1,
                "kopecks":200000,"people":[${state.participants.first().id},-1]}]}"""
            assertEquals(400, send(add.replace(":-1", ":-2"), UUID.randomUUID()).first)
            assertEquals(state, ledger(owner.id, id))
            assertEquals(200, send(add, UUID.randomUUID()).first)
            assertEquals(409, send(add, UUID.randomUUID()).first)
            val updated = ledger(owner.id, id)
            assertEquals(4, updated.purchases.size)
            assertEquals(state.purchases, updated.purchases.filter { it.description != "ужин" })
            assertEquals(
                updated.participants.single { it.name == "Саша" }.id,
                updated.purchases.single { it.description == "ужин" }.payerId,
            )

            val journal = """{"action":"journal","account":$id,"limit":2"""
            val first = send("$journal}").second
            val cursor = first.getValue("cursor")
            val next = send("""$journal,"cursor":$cursor}""").second
            val visibleNames =
                (first.getValue("entries").jsonArray + next.getValue("entries").jsonArray).map {
                    it.jsonObject
                        .getValue("description")
                        .jsonPrimitive.content
                }
            assertEquals(listOf("уборка", "пиво", "такси", "ужин"), visibleNames)
            assertEquals("null", next.getValue("cursor").toString())
            val cursorData = Base64.getUrlDecoder().decode(cursor.jsonPrimitive.content).decodeToString()
            val oldData = JsonObject(Json.parseToJsonElement(cursorData).jsonObject - "ascending")
            val oldCursor = Base64.getUrlEncoder().withoutPadding().encodeToString(oldData.toString().encodeToByteArray())
            val stale = send("""$journal,"cursor":"$oldCursor"}""")
            assertEquals(409, stale.first)
            assertEquals(
                "confirmation_stale",
                stale.second
                    .getValue("error")
                    .jsonObject
                    .getValue("code")
                    .jsonPrimitive.content,
            )
        }

    @Test
    fun `retroactive membership preview and commit preserve totals and retry does not resplit`() =
        testApplication {
            val owner = owner(8978)
            val clock = Clock.fixed(now, ZoneOffset.UTC)
            val api = ExpenseApi(ExpenseService(expenses, clock), DatabaseOperations(db), clock)
            application { routing { api.install(this) } }

            suspend fun send(
                body: String,
                key: UUID? = null,
            ): Pair<Int, JsonObject> {
                val response =
                    client.post("/internal/v1/expenses/${owner.id}") {
                        contentType(ContentType.Application.Json)
                        key?.let { header("Idempotency-Key", it.toString()) }
                        setBody(body)
                    }
                return response.status.value to Json.parseToJsonElement(response.bodyAsText()).jsonObject
            }

            val created = create(owner.id)
            val id = created.account.id
            val drafts =
                listOf(
                    purchase(created, 100_001),
                    purchase(created, 40_000).copy(date = date.minusDays(1), amount = PurchaseAmount(40_000, AmountBasis.PER_PARTICIPANT)),
                )
            expenses.addPurchases(owner.id, created.account.revision(), drafts)
            val before = ledger(owner.id, id)
            val command =
                """{"action":"add_person","account":$id,"version":${before.account.version},"names":["Лена"],
                    "include_previous_expenses":true"""
            val preview = send("""$command,"preview":true}""")
            assertEquals(200, preview.first)
            val previewed = preview.second.getValue("snapshot").jsonObject
            assertEquals("220001", previewed.getValue("total").jsonPrimitive.content)
            val proposedBalance =
                previewed
                    .getValue("balances")
                    .jsonArray
                    .last()
                    .jsonObject
            assertEquals("-55000", proposedBalance.getValue("balance").jsonPrimitive.content)
            assertEquals(before, ledger(owner.id, id))

            val initial =
                """{"date":"$date","description":"ужин","payer":-1,"kopecks":20000,"people":[-1,${before.participants[0].id}]}"""
            val body = """$command,"confirmed_at":"$now","initial_purchases":[$initial]}"""
            assertEquals(400, send(body.replace(":-1", ":-2"), UUID.randomUUID()).first)
            assertEquals(before, ledger(owner.id, id))
            val key = UUID.randomUUID()
            val saved = send(body, key)
            assertEquals(200, saved.first)
            assertEquals(saved, send(body, key))
            assertEquals(409, send(body, UUID.randomUUID()).first)
            val updated = ledger(owner.id, id)
            val member = updated.participants.single { it.name == "Лена" }
            val history = updated.purchases.filter { it.description != "ужин" }
            assertEquals(before.purchases.map { it.totalKopecks }, history.map { it.totalKopecks })
            assertEquals(before.purchases.map { it.payerId }, history.map { it.payerId })
            assertTrue(history.all { it.shares.size == 4 && it.shares.any { share -> share.participantId == member.id } })
            assertEquals(member.id, updated.purchases.single { it.description == "ужин" }.payerId)
            assertEquals(240_001L, updated.summarize().purchases.kopecks)
        }

    @Test
    fun `REST keeps the local addition date only after explicitly choosing new expenses`() =
        testApplication {
            val owner = owner(8979)
            val addedAt = Instant.parse("2026-12-19T22:00:00Z")
            val clock = Clock.fixed(addedAt, ZoneOffset.UTC)
            val repository = ExposedExpenseRepository(db, clock)
            val api = ExpenseApi(ExpenseService(repository, clock), DatabaseOperations(db), clock)
            application { routing { api.install(this) } }

            val created = create(owner.id)
            val account = created.account
            expenses.addPurchases(owner.id, account.revision(), listOf(purchase(created, 100_001)))
            for ((name, policy) in listOf("Оля" to null, "Лена" to true, "Ира" to false)) {
                val version = ledger(owner.id, account.id).account.version
                val field = policy?.let { ""","include_previous_expenses":$it""" }.orEmpty()
                val response =
                    client.post("/internal/v1/expenses/${owner.id}") {
                        contentType(ContentType.Application.Json)
                        header("Idempotency-Key", UUID.randomUUID().toString())
                        setBody(
                            """{"action":"add_person","account":${account.id},"version":$version,"names":["$name"],
                               "confirmed_at":"$addedAt"$field}""",
                        )
                    }
                assertEquals(200, response.status.value, name)
                val result = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val people = result.getValue("people").jsonArray
                val member = people.last().jsonObject
                val expected = LocalDate.of(2026, 12, 20).takeIf { policy == false }
                assertEquals(expected?.toString(), member["new_expenses_since"]?.jsonPrimitive?.content)
                val storedMember = ledger(owner.id, account.id).participants.last()
                assertEquals(expected, storedMember.newExpensesSince)
            }
        }

    @Test
    fun `REST checks owner and version and returns the original receipt on retry`() =
        testApplication {
            val owner = owner(8011)
            val foreign = owner(8012)
            val clock = Clock.fixed(now, ZoneOffset.UTC)
            val api = ExpenseApi(ExpenseService(expenses, clock), DatabaseOperations(db), clock, ExpenseReviewStore(db))
            application { routing { api.install(this) } }

            suspend fun call(
                id: Long,
                body: String,
                key: UUID? = null,
            ): Pair<Int, JsonObject> {
                val response =
                    client.post("/internal/v1/expenses/$id") {
                        contentType(ContentType.Application.Json)
                        key?.let { header("Idempotency-Key", it.toString()) }
                        setBody(body)
                    }
                return response.status.value to Json.parseToJsonElement(response.bodyAsText()).jsonObject
            }
            val created =
                call(
                    owner.id,
                    """{"action":"create","name":"Дача","names":["Маша","Аня","Саша"],"owner_position":0,"confirmed_at":"$now"}""",
                    UUID.randomUUID(),
                )
            assertEquals(200, created.first)
            val id =
                created.second
                    .getValue("account")
                    .jsonObject
                    .getValue("id")
                    .jsonPrimitive.content
                    .toLong()
            val members = ledger(owner.id, id).participants
            val purchase = """{"date":"$date","description":"Пляж","payer":${members[2].id},"kopecks":50000,"per_participant":true,
            "people":[${members[0].id},${members[1].id}]}"""
            val body = """{"action":"purchase","account":$id,"version":0,"purchases":[$purchase],"confirmed_at":"$now"}"""
            val key = UUID.randomUUID()
            assertEquals(404, call(foreign.id, body, key).first)
            val preview = call(owner.id, body.dropLast(1) + ""","preview":true}""")
            assertEquals(
                "100000",
                preview.second
                    .getValue("after")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("total")
                    .jsonPrimitive.content,
            )
            assertTrue(ledger(owner.id, id).purchases.isEmpty())
            val saved = call(owner.id, body, key)
            assertEquals(200, saved.first)
            assertEquals(saved, call(owner.id, body, key))
            assertEquals(409, call(owner.id, body, UUID.randomUUID()).first)
            assertEquals(404, call(foreign.id, body, key).first)

            val entry = ledger(owner.id, id).purchases.single()
            assertEquals(
                entry.id.toString(),
                saved.second
                    .getValue("applied")
                    .jsonArray
                    .single()
                    .jsonPrimitive.content,
            )
            val report = """{"action":"report","account":$id}"""
            assertEquals(404, call(foreign.id, report).first)
            assertEquals(
                entry.id.toString(),
                call(owner.id, report)
                    .second
                    .getValue("purchases")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("id")
                    .jsonPrimitive.content,
            )
            val edit = """{"action":"edit_purchase","account":$id,"version":1,"entry":${entry.id},
            "purchases":[${purchase.replace("50000", "40000")}],"confirmed_at":"$now"}"""
            assertEquals(200, call(owner.id, edit, UUID.randomUUID()).first)
            assertEquals(80_000L, ledger(owner.id, id).summarize().purchases.kopecks)
            val void = """{"action":"void_purchase","account":$id,"version":2,"entry":${entry.id},"confirmed_at":"$now"}"""
            assertEquals(200, call(owner.id, void, UUID.randomUUID()).first)
            assertTrue(
                call(owner.id, report)
                    .second
                    .getValue("purchases")
                    .jsonArray
                    .isEmpty(),
            )
            val journal = call(owner.id, """{"action":"journal","account":$id}""")
            assertEquals(
                "true",
                journal.second
                    .getValue("entries")
                    .jsonArray
                    .single()
                    .jsonObject
                    .getValue("voided")
                    .jsonPrimitive.content,
            )
            assertEquals(
                "0",
                journal.second
                    .getValue("total")
                    .jsonPrimitive.content,
            )
            expenses.addRepayment(
                owner.id,
                ExpenseRevision(id, 3),
                NewExpenseRepayment(date, members[0].id, members[2].id, 100),
            )
            val totals = call(owner.id, """{"action":"snapshot","account":$id}""").second
            assertEquals("0", totals.getValue("count").jsonPrimitive.content)
            assertEquals("1", totals.getValue("operation_count").jsonPrimitive.content)
            users.saveUser(owner.copy(status = UserStatus.REVOKED), now)
            assertEquals(403, call(owner.id, body, key).first)
        }

    @Test
    fun `confirmed account deletion removes active and archived accounts and retires old receipts`() =
        testApplication {
            val owner = owner(8020)
            val foreign = owner(8021)
            val clock = Clock.fixed(now, ZoneOffset.UTC)
            val api = ExpenseApi(ExpenseService(expenses, clock), DatabaseOperations(db), clock, ExpenseReviewStore(db))
            application { routing { api.install(this) } }

            suspend fun call(
                userId: Long,
                body: String,
                key: UUID? = null,
            ): Pair<Int, JsonObject> {
                val response =
                    client.post("/internal/v1/expenses/$userId") {
                        contentType(ContentType.Application.Json)
                        key?.let { header("Idempotency-Key", it.toString()) }
                        setBody(body)
                    }
                return response.status.value to Json.parseToJsonElement(response.bodyAsText()).jsonObject
            }

            for (archived in listOf(false, true)) {
                val create = """{"action":"create","name":"Дача","names":["Маша","Аня"],"confirmed_at":"$now"}"""
                val creationKey = UUID.randomUUID()
                val initial = call(owner.id, create, creationKey)
                assertEquals(200, initial.first)
                val id =
                    initial.second
                        .getValue("account")
                        .jsonObject
                        .getValue("id")
                        .jsonPrimitive.content
                        .toLong()
                val ledger = ledger(owner.id, id)
                expenses.addPurchases(owner.id, ledger.account.revision(), listOf(purchase(ledger, 101)))
                if (archived) expenses.archive(owner.id, ExpenseRevision(id, 1), now)
                val version = if (archived) 2 else 1
                val request = """{"action":"delete_account","account":$id,"version":$version,"confirmed_at":"$now"}"""
                val preview = call(owner.id, request.dropLast(1) + ""","preview":true}""")
                assertEquals(200, preview.first)
                assertEquals(
                    "1",
                    preview.second
                        .getValue("entry_count")
                        .jsonPrimitive.content,
                )
                assertEquals(409, call(owner.id, request.replace("\"version\":$version", "\"version\":0"), UUID.randomUUID()).first)
                val deletionKey = UUID.randomUUID()
                assertEquals(404, call(foreign.id, request, deletionKey).first)
                val deleted = call(owner.id, request, deletionKey)
                assertEquals(200, deleted.first)
                assertEquals(setOf("deleted"), deleted.second.keys)
                assertEquals(deleted, call(owner.id, request, deletionKey))
                assertEquals(410, call(owner.id, create, creationKey).first)
                assertNull(expenses.find(owner.id, id))
                assertTrue(expenses.listActive(owner.id).none { it.id == id })
                assertTrue(expenses.listArchive(owner.id, null, 10).none { it.id == id })
                assertFalse(ExpenseReviewStore(db).pending(ExpenseReviewRef(owner.id, id)))
            }
        }

    @Test
    fun `group delete validates the full scope and replays its receipt after new accounts`() =
        testApplication {
            val owner = owner(8030)
            val foreign = owner(8031)
            val foreignAccount = create(foreign.id)
            val clock = Clock.fixed(now, ZoneOffset.UTC)
            val api = ExpenseApi(ExpenseService(expenses, clock), DatabaseOperations(db), clock, ExpenseReviewStore(db))
            application { routing { api.install(this) } }

            suspend fun call(
                body: String,
                key: UUID? = null,
                userId: Long = owner.id,
            ): Pair<Int, JsonObject> {
                val response =
                    client.post("/internal/v1/expenses/$userId") {
                        contentType(ContentType.Application.Json)
                        key?.let { header("Idempotency-Key", it.toString()) }
                        setBody(body)
                    }
                return response.status.value to Json.parseToJsonElement(response.bodyAsText()).jsonObject
            }

            suspend fun preview(scope: String): JsonObject {
                val (status, body) = call("""{"action":"delete_accounts","scope":"$scope","preview":true}""")
                assertEquals(200, status)
                return body
            }

            fun apply(
                scope: String,
                preview: JsonObject,
            ): String =
                """{"action":"delete_accounts","scope":"$scope","fingerprint":${preview.getValue("fingerprint")},"confirmed_at":"$now"}"""

            val create = """{"action":"create","name":"Поездка","names":["Маша","Аня"],"confirmed_at":"$now"}"""
            val oldKey = UUID.randomUUID()
            val archived = mutableListOf<Long>()
            repeat(10) { index ->
                val (status, result) = call(create, if (index == 0) oldKey else UUID.randomUUID())
                assertEquals(200, status)
                val id =
                    result
                        .getValue("account")
                        .jsonObject
                        .getValue("id")
                        .jsonPrimitive.content
                        .toLong()
                val ledger = ledger(owner.id, id)
                expenses.addPurchases(owner.id, ledger.account.revision(), listOf(purchase(ledger, 101)))
                expenses.archive(owner.id, ExpenseRevision(id, 1), now)
                archived += id
            }
            val activeKey = UUID.randomUUID()
            val activeReceipt = call(create, activeKey)
            assertEquals(200, activeReceipt.first)
            val active = expenses.listActive(owner.id).single()
            val archive = preview("archive")
            assertEquals(10, archive.getValue("accounts").jsonArray.size)
            assertEquals(11, preview("all").getValue("accounts").jsonArray.size)
            assertEquals(400, call("""{"action":"delete_accounts","scope":"all","preview":true,"entries":[]}""").first)
            assertEquals(400, call("""{"action":"delete_accounts","preview":true}""").first)

            expenses.addCategory(owner.id, active.revision(), "Транспорт")
            val (contextStatus, context) = call("""{"action":"dialog_context"}""")
            assertEquals(200, contextStatus)
            val accountContext =
                context
                    .getValue("accounts")
                    .jsonArray
                    .single()
                    .jsonObject
            assertEquals(setOf("name", "categories", "people", "owner"), accountContext.keys)
            assertEquals(
                "Транспорт",
                accountContext
                    .getValue("categories")
                    .jsonArray
                    .single()
                    .jsonPrimitive.content,
            )
            val archiveKey = UUID.randomUUID()
            val request = apply("archive", archive)
            assertEquals(409, call(request, UUID.randomUUID(), foreign.id).first)
            val rollback = OperationRequest(UUID.randomUUID(), "agent", "expense_test", "rollback", owner.id)
            assertError(ErrorCode.INVALID_STATE) {
                DatabaseOperations(db).execute(rollback, now, authorize = {}) {
                    val fingerprint = archive.getValue("fingerprint").jsonPrimitive.content
                    expenses.deleteSelection(owner.id, ExpenseDeletionScope.ARCHIVE, fingerprint)
                    throw DomainException(ErrorCode.INVALID_STATE)
                }
            }
            assertEquals(archive, preview("archive"))
            assertEquals(200, call(create, oldKey).first)
            val receipt = call(request, archiveKey)
            assertEquals(200, receipt.first)
            assertEquals(
                "10",
                receipt.second
                    .getValue("deleted_count")
                    .jsonPrimitive.content,
            )
            archived.forEach { assertNull(expenses.find(owner.id, it)) }
            assertEquals(410, call(create, oldKey).first)
            assertEquals(active.id, expenses.listActive(owner.id).single().id)
            assertEquals(activeReceipt, call(create, activeKey))
            assertEquals(409, call(apply("archive", preview("archive")), UUID.randomUUID()).first)

            val all = preview("all")
            val newAccount = create(owner.id)
            assertEquals(409, call(apply("all", all), UUID.randomUUID()).first)
            assertEquals(receipt, call(request, archiveKey))
            assertEquals(409, call(apply("all", preview("all")), archiveKey).first)
            val allRequest = apply("all", preview("all"))
            val statuses =
                coroutineScope {
                    List(2) { async { call(allRequest, UUID.randomUUID()).first } }.awaitAll()
                }
            assertEquals(listOf(200, 409), statuses.sorted())
            assertNull(expenses.find(owner.id, newAccount.account.id))
            assertEquals(foreignAccount.account.id, expenses.listActive(foreign.id).single().id)
            users.saveUser(owner.copy(status = UserStatus.REVOKED), now)
            assertEquals(403, call(request, archiveKey).first)
        }

    @Test
    fun `postgres dump and restore preserves archived shares and the monthly question`() =
        runBlocking {
            val owner = owner(8013)
            val initial = create(owner.id)
            val member = initial.participants.first()
            val draft = purchase(initial, 100)
            expenses.addPurchases(owner.id, initial.account.revision(), listOf(draft))
            val archived = expenses.archive(owner.id, ExpenseRevision(initial.account.id, 1), now)
            val expected = ledger(owner.id, archived.id)
            val source = postgres.databaseName
            val destination = "expense_restore"
            val file = "/tmp/expense-pilot.dump"
            container("pg_dump", "--username", postgres.username, "--dbname", source, "--format=custom", "--file=$file")
            container("createdb", "--username", postgres.username, destination)
            container("pg_restore", "--username", postgres.username, "--dbname", destination, "--exit-on-error", file)
            val url = postgres.jdbcUrl.substringBeforeLast('/') + "/" + destination
            CoreDatabase.connect(DatabaseConfig(url, postgres.username, postgres.password, poolSize = 2)).use { restored ->
                restored.migrate()
                val found = ExposedExpenseRepository(restored).find(owner.id, archived.id)
                assertEquals(expected, found)
                assertEquals(
                    ExpenseShare(member.id, 34),
                    found
                        ?.purchases
                        ?.single()
                        ?.shares
                        ?.first(),
                )
                assertFalse(ExpenseReviewRef(owner.id, archived.id) in ExpenseReviewStore(restored).due(expenseReviewDue(archived)))
            }
        }

    private fun container(vararg command: String) {
        val result = postgres.execInContainer(*command)
        assertEquals(0, result.exitCode, result.stderr)
    }

    private suspend fun owner(chatId: Long): User =
        users
            .createUser(chatId, Gender.UNSPECIFIED, now)
            .copy(
                status = UserStatus.ACTIVE,
                name = "Маша",
                timezone = zone,
                onboardedAt = now,
            ).also { users.saveUser(it, now) }

    private suspend fun create(userId: Long): ExpenseLedger =
        expenses.create(userId, NewExpenseAccount("Дача", listOf("Маша", "Аня", "Саша"), 0), now)

    private suspend fun ledger(
        userId: Long,
        accountId: Long,
    ): ExpenseLedger = checkNotNull(expenses.find(userId, accountId))

    private fun purchase(
        ledger: ExpenseLedger,
        kopecks: Long,
    ): NewExpensePurchase =
        NewExpensePurchase(
            date,
            "Бензин",
            ledger.participants.first().id,
            PurchaseAmount(kopecks, AmountBasis.TOTAL),
            ledger.participants.reversed().map { it.id },
        )

    private fun execute(
        sql: String,
        vararg arguments: Any?,
    ) {
        db.dataSource().connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                arguments.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
                statement.executeUpdate()
            }
        }
    }
}

private fun ExpenseAccount.revision(): ExpenseRevision = ExpenseRevision(id, version)

private fun ExpenseAccount.archivePosition(): ExpenseArchivePosition = ExpenseArchivePosition(checkNotNull(archivedAt), id)

private inline fun assertError(
    code: ErrorCode,
    action: () -> Unit,
) {
    assertEquals(code, assertThrows<DomainException>(action).error)
}

private inline fun assertForeignKey(action: () -> Unit) {
    assertEquals("23503", assertThrows<SQLException>(action).sqlState)
}
