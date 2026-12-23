package theseus.agent.eval

import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.runTestApplication
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.testcontainers.postgresql.PostgreSQLContainer
import theseus.agent.expense.ExpenseFlow
import theseus.agent.expense.expenseLinkPayload
import theseus.agent.llm.LlmClient
import theseus.agent.pipeline.FakeDialogs
import theseus.agent.pipeline.ReminderActions
import theseus.agent.pipeline.ReplyRenderer
import theseus.agent.system.AdminCommands
import theseus.agent.system.BotReply
import theseus.agent.system.InMemoryAgentStore
import theseus.agent.system.Incoming
import theseus.agent.system.McpOperations
import theseus.agent.system.Onboarding
import theseus.agent.system.OutgoingOperations
import theseus.agent.system.ReminderReplyLinks
import theseus.agent.system.RestReply
import theseus.agent.system.SystemCore
import theseus.agent.system.SystemHandler
import theseus.agent.system.finishWithParts
import theseus.agent.system.replyParts
import theseus.agent.texts.Texts
import theseus.core.adapters.db.CoreDatabase
import theseus.core.adapters.db.DatabaseOperations
import theseus.core.adapters.db.ExposedExpenseRepository
import theseus.core.adapters.db.ExposedUserRepository
import theseus.core.adapters.expense.ExpenseApi
import theseus.core.application.ExpenseRevision
import theseus.core.application.NewExpenseAccount
import theseus.core.application.NewExpensePurchase
import theseus.core.application.NewExpenseRepayment
import theseus.core.application.expense.ExpenseService
import theseus.core.config.DatabaseConfig
import theseus.core.domain.expense.AmountBasis
import theseus.core.domain.expense.ExpenseLedger
import theseus.core.domain.expense.PurchaseAmount
import theseus.core.domain.user.Gender
import theseus.core.domain.user.UserStatus
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.time.Duration.Companion.minutes

internal val tripCases =
    listOf("Командировка", "Дача", "Сочи", "Казань", "Питер", "Сочи: описание покупки").mapIndexed { index, name ->
        buildJsonObject {
            put("id", "expense-trip-${index + 1}")
            put("category", "expenses")
            put("trip", name)
            put(
                "context",
                buildJsonObject {
                    put("name", "Настя")
                    put("now_local", "2026-12-21T17:00")
                },
            )
        }
    }

internal class TripResult(
    val transcript: String,
    failure: String?,
    kind: String,
) {
    val assessment =
        buildJsonObject {
            put("automatic_pass", failure == null)
            put("failure", failure)
            if (failure != null) put("failure_kind", kind)
            put("manual_status", "pending")
        }
}

/** Расходы проходят через production REST и отдельную PostgreSQL. */
internal suspend fun runTrip(
    harness: EvalHarness,
    llm: LlmClient,
    checkpoint: (String) -> Unit = {},
): TripResult =
    withTimeout(15.minutes) {
        lateinit var result: TripResult
        PostgreSQLContainer("postgres:17-alpine").use { postgres ->
            postgres.start()
            CoreDatabase.connect(DatabaseConfig(postgres.jdbcUrl, postgres.username, postgres.password, 4)).use { db ->
                db.migrate()
                runTestApplication {
                    val now = harness.clock.instant()
                    val users = ExposedUserRepository(db)
                    val owner =
                        users.createUser(1, Gender.FEMALE, now).copy(
                            status = UserStatus.ACTIVE,
                            name = "Настя",
                            timezone = ZoneId.of("Europe/Moscow"),
                            onboardedAt = now,
                        )
                    users.saveUser(owner, now)
                    val repo = ExposedExpenseRepository(db, harness.clock)
                    val api = ExpenseApi(ExpenseService(repo, harness.clock), DatabaseOperations(db), harness.clock)
                    application { routing { api.install(this) } }
                    val system =
                        SystemCore { _, path, body, operation ->
                            if (!path.startsWith("/expenses/") && !path.startsWith("/internal/v1/expenses/")) {
                                RestReply(404, buildJsonObject {})
                            } else {
                                val response =
                                    client.post("/internal/v1/expenses/${owner.id}") {
                                        contentType(ContentType.Application.Json)
                                        operation?.let { header("Idempotency-Key", it.toString()) }
                                        setBody(body.toString())
                                    }
                                RestReply(response.status.value, objectJson(response.bodyAsText()))
                            }
                        }
                    val dialogue = TripDialogue(harness, TripRun(harness.case, llm, checkpoint), system, repo, owner.id)
                    result = dialogue.run(harness.case.string("trip"))
                }
            }
        }
        result
    }

internal class TripCheck(
    message: String,
) : IllegalStateException(message)

internal fun tripCheck(
    condition: Boolean,
    message: String,
) {
    if (!condition) throw TripCheck(message)
}

internal class TripDialogue(
    private val harness: EvalHarness,
    private val llm: TripRun,
    system: SystemCore,
    private val repo: ExposedExpenseRepository,
    private val owner: Long,
) {
    private val store = InMemoryAgentStore()
    private val dialogs = FakeDialogs()
    private val flow = ExpenseFlow(system, store, harness.clock)
    private val transcript = mutableListOf<String>()
    private var failureKind = "scenario"
    private val handler =
        harness.handler(llm, store, dialogs, system, expenseBackend = system, expenseTrace = { calls ->
            transcript += "После обработки вызовов · ${calls.map { it.argumentsJson }}"
        }) { event ->
            when {
                "error=" in event -> failureKind = "application"
                "reason=" in event -> failureKind = "guard"
                "stage=llm" in event -> failureKind = "scenario"
            }
            if ("reason=" in event || "error=" in event || "source=" in event) transcript += event.substringAfter(", ")
        }
    private val texts = Texts.load("texts/agent.properties")
    private val actions =
        ReminderActions(harness.core, store, McpOperations(store, harness.core), ReplyRenderer(texts), texts, harness.clock)
    private val operations = OutgoingOperations(store, system)
    private val systemHandler =
        SystemHandler(
            harness.core,
            store,
            operations,
            Onboarding(store, operations, texts, harness.clock, emptyList()),
            AdminCommands(system, operations, texts),
            -1L,
            "test",
            texts,
            reminderActions = actions,
            dialogs = dialogs,
            clock = harness.clock,
            expenses = flow,
        )
    private val reminderLinks = ReminderReplyLinks(store, dialogs, harness.clock)
    private var sequence = 0L

    suspend fun run(name: String): TripResult {
        val failure =
            try {
                when (name) {
                    "Командировка" -> businessTrip()
                    "Дача" -> countryHouse()
                    "Сочи" -> sochi()
                    "Казань" -> kazan()
                    "Питер" -> petersburg()
                    "Сочи: описание покупки" -> sochiDescription()
                    else -> error(name)
                }
                null
            } catch (_: StepComplete) {
                null
            } catch (issue: TripCheck) {
                issue.message
            }
        return TripResult((transcript + listOfNotNull(failure)).joinToString("\n\n"), failure, llm.failureKind ?: failureKind)
    }

    suspend fun say(
        text: String,
        reply: TripMessage? = null,
    ): TripMessage {
        llm.next()
        failureKind = "scenario"
        return turn(Incoming("trip-${++sequence}", 1, text = text, replyMessageId = reply?.id), text)
    }

    suspend fun answerWithoutModel(text: String): TripMessage {
        val requestsBefore = llm.requests
        val answer = say(text)
        tripCheck(llm.requests == requestsBefore, "Ответ на уточнение вызвал модель.")
        return answer
    }

    suspend fun click(
        message: TripMessage,
        label: String,
    ): TripMessage {
        val button =
            message.reply.buttons
                .flatten()
                .singleOrNull { it.text == label }
                ?: throw TripCheck("Нет кнопки «$label».")
        return turn(Incoming("trip-${++sequence}", 1, callback = button.data, callbackMessageId = message.id), "[$label]")
    }

    suspend fun save(
        text: String,
        reply: TripMessage? = null,
        history: String? = null,
    ): TripMessage {
        val answer = say(text, reply)
        val card = if (history == null) answer else click(answer, history)
        return click(card, "Сохранить")
    }

    private suspend fun turn(
        input: Incoming,
        label: String,
    ): TripMessage {
        val start = transcript.size
        val user = requireNotNull(harness.core.findUserByChat(1))
        val response =
            systemHandler.handle(input) ?: run {
                systemHandler.beginDialogue(input)
                val answer =
                    handler.handleReply(1, requireNotNull(input.text), input.id, input.replyMessageId)
                        ?: throw TripCheck("Нет ответа на «$label».")
                store.finishWithParts(input.id, answer)
                answer
            }
        var id = 0L
        for ((part, key) in store.replyParts(input.id, response)) {
            id = ++sequence
            if (key?.let(::expenseLinkPayload) != null) {
                flow.sent(user.id, user.chatId, id, key, input.id)
            } else {
                reminderLinks.sent(input.id, user.chatId, id, part, key)
            }
        }
        store.delivered(input.id)
        transcript += "$label → ${response.text}"
        val accounts =
            repo.listActive(owner).map { account ->
                val summary = requireNotNull(repo.find(owner, account.id)).summarize()
                val balances = summary.byParticipant.associate { it.participant.name to it.balance }
                "${account.name} · ${summary.purchases.count} покупок · ${summary.purchases.kopecks} коп. · балансы в копейках $balances"
            }
        transcript += "Состояние · $accounts · напоминания ${harness.state.values.map { it.startLocal }}"
        llm.checkpoint(transcript.drop(start).joinToString("\n\n"))
        return TripMessage(id, response)
    }

    suspend fun ledger(
        name: String,
        total: Long,
        count: Int,
    ): ExpenseLedger {
        val account =
            repo.listActive(owner).singleOrNull { it.name.equals(name, ignoreCase = true) }
                ?: throw TripCheck("Счёт «$name» отсутствует.")
        val state = requireNotNull(repo.find(owner, account.id))
        state.checkTripEntries(name, count, llm.step, harness.case.string("trip"))
        val totals = state.summarize().purchases
        tripCheck(
            totals.kopecks == total * 100 && totals.count == count,
            "В «$name» ожидались $count покупок на $total ₽. Получено ${totals.count} на ${totals.kopecks / 100.0} ₽.",
        )
        transcript += "БД · $name · ${totals.count} покупок · ${totals.kopecks / 100.0} ₽ · " +
            "доли в копейках ${state.summarize().byParticipant.map { it.share }}"
        return state
    }

    suspend fun seedAccount(
        name: String,
        people: List<String>,
    ): ExpenseLedger = repo.create(owner, NewExpenseAccount(name, people, 0), harness.clock.instant())

    suspend fun seedKazan() {
        val state = seedAccount("Казань", listOf("Настя", "Лена", "Максим", "Дима"))
        val ids = state.participants.map { it.id }

        fun entry(
            description: String,
            payer: Int,
            rubles: Long,
            people: List<Long>,
        ) = NewExpensePurchase(LocalDate.of(2026, 12, 21), description, ids[payer], PurchaseAmount(rubles * 100, AmountBasis.TOTAL), people)
        repo.addPurchases(
            owner,
            ExpenseRevision(state.account.id, state.account.version),
            listOf(
                entry("квартира", 0, 16000, ids),
                entry("бар", 2, 3000, ids.take(3)),
                entry("музей", 1, 2000, ids),
                entry("такси", 3, 1200, listOf(ids[0], ids[3])),
            ),
        )
        val saved = requireNotNull(repo.find(owner, state.account.id))
        repo.addRepayment(
            owner,
            ExpenseRevision(saved.account.id, saved.account.version),
            NewExpenseRepayment(LocalDate.of(2026, 12, 21), ids[2], ids[0], 200000),
        )
    }

    fun reminderTime(expected: String) {
        val actual =
            harness.state.values
                .singleOrNull()
                ?.startLocal
        tripCheck(actual == LocalDateTime.parse(expected), "Напоминание ожидалось на $expected. Получено $actual.")
    }
}

internal data class TripMessage(
    val id: Long,
    val reply: BotReply,
)
