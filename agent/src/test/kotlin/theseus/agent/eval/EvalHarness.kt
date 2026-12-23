package theseus.agent.eval

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import theseus.agent.core.CoreClient
import theseus.agent.core.CoreUser
import theseus.agent.core.ToolResult
import theseus.agent.core.ToolSpec
import theseus.agent.dialog.DialogEntry
import theseus.agent.dialog.ReminderReplyTarget
import theseus.agent.expense.ExpenseCards
import theseus.agent.expense.ExpenseRender
import theseus.agent.expense.ExpenseReports
import theseus.agent.llm.LlmClient
import theseus.agent.llm.Role
import theseus.agent.pipeline.FakeDialogs
import theseus.agent.pipeline.MessageHandler
import theseus.agent.pipeline.ReminderActions
import theseus.agent.pipeline.ReplyRenderer
import theseus.agent.prompt.PromptBuilder
import theseus.agent.system.BotReply
import theseus.agent.system.InMemoryAgentStore
import theseus.agent.system.McpOperations
import theseus.agent.system.RestReply
import theseus.agent.system.SystemCore
import theseus.agent.texts.Texts
import theseus.core.adapters.mcp.ReminderTools
import theseus.core.application.OperationReply
import theseus.core.application.Operations
import theseus.core.application.ReminderRepository
import theseus.core.application.ReminderService
import theseus.core.application.UserRepository
import theseus.core.application.UserService
import theseus.core.domain.reminder.NewReminder
import theseus.core.domain.reminder.PartOfDay
import theseus.core.domain.reminder.Recurrence
import theseus.core.domain.reminder.RecurrenceResolver
import theseus.core.domain.reminder.Reminder
import theseus.core.domain.reminder.ReminderSchedule
import theseus.core.domain.reminder.ReminderStatus
import theseus.core.domain.reminder.WhenResolver
import theseus.core.domain.user.Gender
import theseus.core.domain.user.User
import theseus.core.domain.user.UserRole
import theseus.core.domain.user.UserStatus
import java.time.Clock
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

/** Изолированный core: настоящие сервисы и адаптеры, репозитории только в памяти. */
internal class EvalHarness(
    val data: EvalData,
    val case: JsonObject,
) {
    val context = data.context(case)
    val clock: Clock = Clock.fixed(now(context).atZone(zone(context)).toInstant(), zone(context))
    val state = linkedMapOf<Long, Reminder>()
    val executed = mutableListOf<JsonObject>()
    private val user =
        User(1, 1, UserRole.USER, UserStatus.ACTIVE, context.string("name"), Gender.FEMALE, zone(context), clock.instant(), clock.instant())
    private val users = mockk<UserRepository>()
    private val repository = mockk<ReminderRepository>()
    private val operations = mockk<Operations>()
    private val texts = Texts.load("texts/agent.properties")
    private val coreTexts =
        theseus.core.texts.Texts
            .load("texts/core.properties")
    private val tools: ReminderTools

    init {
        coEvery { users.findById(any()) } answers { user.takeIf { firstArg<Long>() == 1L } }
        coEvery { users.findByChatId(any()) } returns user
        coEvery { repository.withUserLock<Any?>(any(), any()) } coAnswers { secondArg<suspend () -> Any?>().invoke() }
        coEvery { repository.list(any()) } answers { state.values.filter { it.userId == firstArg<Long>() } }
        coEvery { repository.find(any(), any()) } answers { state[secondArg<Long>()]?.takeIf { it.userId == firstArg<Long>() } }
        coEvery { repository.save(any(), any()) } answers { firstArg<Reminder>().also { state[it.id] = it } }
        coEvery { repository.create(any(), any()) } answers {
            val value = firstArg<NewReminder>()
            Reminder(
                (state.keys.maxOrNull() ?: 0) + 1,
                value.userId,
                value.text,
                value.timezone,
                value.startLocal,
                value.recurrenceRule,
                ReminderStatus.ACTIVE,
                value.nextFireAt,
                null,
                clock.instant(),
                parentId = value.parentId,
            ).also { state[it.id] = it }
        }
        coEvery { operations.execute(any(), any(), any(), any()) } coAnswers {
            thirdArg<suspend () -> Unit>().invoke()
            arg<suspend () -> OperationReply>(3).invoke()
        }
        val service = ReminderService(repository, UserService(users), WhenResolver(LocalTime.of(9, 0)), clock)
        tools = ReminderTools(service, coreTexts, operations)
        data.reminders(case["fixture"]?.jsonPrimitive?.content ?: "empty").forEach { row ->
            val repeated = row["recurrence"] as? JsonObject
            val schedule = repeated?.let { RecurrenceResolver().normalize(recurrence(it), now(context).toLocalDate()) }
            val local =
                schedule?.startLocal ?: row.getValue("when").jsonObject.let {
                    LocalDate.parse(it.string("date")).atTime(LocalTime.parse(it.string("time")))
                }
            val id = row.string("id").toLong()
            state[id] =
                Reminder(
                    id,
                    1,
                    row.string("text"),
                    zone(context),
                    local,
                    schedule?.rule,
                    ReminderStatus.valueOf(row.string("status").uppercase()),
                    local.atZone(zone(context)).toInstant(),
                    null,
                    clock.instant(),
                )
            val value = state.getValue(id)
            state[id] = value.copy(nextFireAt = ReminderSchedule().next(value, clock.instant()))
        }
    }

    val core =
        object : CoreClient {
            override suspend fun findUserByChat(chatId: Long) =
                CoreUser(1, 1, "active", user.name, context.string("gender"), user.timezone!!.id)

            override suspend fun listTools(): List<ToolSpec> =
                ReminderTools.names.map { name ->
                    val path = data.root.resolve("core/src/main/resources/mcp")
                    ToolSpec(
                        name,
                        java.nio.file.Files
                            .readString(path.resolve("$name.md")),
                        objectJson(
                            java.nio.file.Files
                                .readString(path.resolve("$name.schema.json")),
                        ),
                    )
                }

            override suspend fun callTool(
                userId: Long,
                name: String,
                arguments: JsonObject,
            ) = callTool(userId, name, arguments, UUID.randomUUID())

            override suspend fun callTool(
                userId: Long,
                name: String,
                arguments: JsonObject,
                operationId: UUID,
                confirmation: JsonObject?,
            ): ToolResult {
                val result = tools.call(name, userId, arguments, operationId.toString(), confirmation)
                executed +=
                    buildJsonObject {
                        put("tool", name)
                        put("args", arguments)
                        put("result", objectJson(result.json))
                        put("error", result.isError)
                    }
                return ToolResult(result.json, result.isError)
            }
        }

    suspend fun run(llm: LlmClient): BotReply? {
        val dialogs = FakeDialogs()
        val history =
            case.rows("history").mapNotNull { value ->
                val row = value.jsonObject
                row["content"]?.jsonPrimitive?.content?.let { row.string("role") to it }
            }
        dialogs.session =
            dialogs.session.copy(
                entries =
                    history.mapIndexed { index, (role, content) ->
                        DialogEntry(index + 1L, if (role == "user") Role.USER else Role.ASSISTANT, content)
                    },
            )
        val reply = case["reply_to"] as? JsonObject
        if (reply?.get("source")?.jsonPrimitive?.content == "agent_reply") {
            dialogs.rememberReply(
                1,
                1,
                ReminderReplyTarget(reply.string("reminder_id").toLong(), reply.string("kind"), reply.string("timezone")),
                clock.instant(),
            )
        }
        val store = InMemoryAgentStore()
        val expenseReport = reply?.get("source")?.jsonPrimitive?.content == "expense_report"
        if (expenseReport) {
            val render = ExpenseRender(Texts.load("expense/texts.properties"), clock)
            val cards = ExpenseCards(store, render)
            val report = ExpenseReports(cards, render).report(vacationSnapshot(), 13)
            cards.sent(1, 1, 1, report.parts.single().operationKey, null)
        }
        val system =
            SystemCore { _, _, _, _ ->
                RestReply(
                    200,
                    if (expenseReport) {
                        JsonObject(emptyMap())
                    } else {
                        reply
                            ?: JsonObject(emptyMap())
                    },
                )
            }
        return handler(llm, store, dialogs, system)
            .handleReply(1, case.string("input"), case.string("id"), reply?.let { 1L })
    }

    fun handler(
        llm: LlmClient,
        store: InMemoryAgentStore,
        dialogs: FakeDialogs,
        system: SystemCore,
        usage: theseus.agent.system.UsageRecorder = theseus.agent.system.NoUsageRecorder,
        expenseBackend: SystemCore? = null,
        expenseTrace: ((List<theseus.agent.llm.ToolCall>) -> Unit)? = null,
        traceSink: ((String) -> Unit)? = null,
    ): MessageHandler {
        val renderer = ReplyRenderer(texts)
        val actions = ReminderActions(core, store, McpOperations(store, core), renderer, texts, clock)
        val expenseCore = if (case["expense_fixture"]?.jsonPrimitive?.content == "vacation") vacationCore() else standardExpenseCore()
        return MessageHandler(
            core,
            llm,
            PromptBuilder.fromResources(texts),
            renderer,
            texts,
            clock,
            actions = actions,
            dialogs = dialogs,
            systemCore = system,
            usage = usage,
            expenseTrace = expenseTrace,
            traceSink = traceSink,
            store = store,
            expenses = theseus.agent.expense.ExpenseFlow(expenseBackend ?: expenseCore, store, clock),
        )
    }

    private val vacationAccount = """{"id":8,"name":"Отпуск","timezone":"Europe/Moscow","version":2,"owner_participant":10}"""
    private val beach =
        """{"id":91,"kind":"purchase","date":"2026-12-21","description":"пляж","payer":13,"total":123450,"kopecks":123450,
           "shares":[{"person":10,"kopecks":61725},{"person":12,"kopecks":61725}]}"""
    private val chocolates =
        """{"id":92,"kind":"purchase","date":"2026-12-21","description":"шоколадки","payer":13,"total":93000,"kopecks":93000,
           "shares":[{"person":10,"kopecks":23250},{"person":11,"kopecks":23250},{"person":12,"kopecks":23250},{"person":13,"kopecks":23250}]}"""

    private fun vacationSnapshot() =
        objectJson(
            """{"account":$vacationAccount,"people":[{"id":10,"name":"Настя","active":true},{"id":11,"name":"Паша","active":true},
            {"id":12,"name":"Оля","active":true},{"id":13,"name":"Олег","active":true}],"total":2911150,"count":7,
            "balances":[],"purchases":[$beach,$chocolates]}""",
        )

    private fun vacationCore() =
        SystemCore { _, _, body, operation ->
            check(operation == null)
            val response =
                when (body?.string("action")) {
                    "accounts" -> """{"accounts":[$vacationAccount]}"""
                    "dialog_context" -> """{"accounts":[{"name":"Отпуск","people":["Настя","Паша","Оля","Олег"],"owner":"Настя"}]}"""
                    "snapshot" -> vacationSnapshot().toString()
                    "purchase_entry" -> if (body["entry"]?.jsonPrimitive?.content == "91") beach else chocolates
                    "edit_purchase" -> """{"snapshot":${vacationSnapshot()},"after":[]}"""
                    else -> """{"accounts":[]}"""
                }
            RestReply(200, objectJson(response))
        }

    private fun standardExpenseCore() =
        SystemCore { _, _, body, operation ->
            check(operation == null) { "В eval подтверждение расходов не выполняется" }
            val response =
                when (body?.string("action")) {
                    "accounts" -> """{"accounts":[{"id":8,"name":"Дача"}]}"""
                    "dialog_context" -> """{"accounts":[{"name":"Дача","categories":["Еда","Транспорт"]}]}"""
                    "archive_list" -> """{"accounts":[{"id":9,"name":"Поездка","archived_at":"2026-11-01T10:00:00Z"}]}"""
                    "delete_accounts" -> {
                        val scope = body["scope"].toString()
                        val active = if (body.string("scope") == "all") """{"id":8,"name":"Дача"},""" else ""
                        """{"scope":$scope,"fingerprint":"eval","accounts":[$active{"id":9,"name":"Поездка","archived_at":"2026-11-01T10:00:00Z"}]}"""
                    }
                    "snapshot" ->
                        """{"account":{"id":8,"name":"Дача","timezone":"Europe/Moscow","version":1,"owner_participant":10},
                        "people":[{"id":10,"name":"Аня","active":true},{"id":11,"name":"Саша","active":true},
                        {"id":12,"name":"Маша","active":true}],
                        "categories":[{"id":1,"name":"Еда"},{"id":2,"name":"Транспорт"}],
                        "balances":[],"total":0,"count":0}"""
                    else -> """{"accounts":[]}"""
                }
            RestReply(200, objectJson(response))
        }
}

internal fun recurrence(value: JsonObject): Recurrence =
    Recurrence(
        value.string("freq"),
        value["interval"]?.jsonPrimitive?.int ?: 1,
        value.rows("by_weekday").map { it.jsonPrimitive.content },
        value.rows("by_month_day").map { it.jsonPrimitive.int },
        value.rows("by_month").map { it.jsonPrimitive.int },
        value["time"]?.jsonPrimitive?.content?.let(LocalTime::parse),
        value["start_date"]?.jsonPrimitive?.content?.let(LocalDate::parse),
        value["until"]
            ?.takeUnless {
                it == JsonNull
            }?.jsonPrimitive
            ?.content
            ?.let(LocalDate::parse),
        value["count"]?.takeUnless { it == JsonNull }?.jsonPrimitive?.int,
        value["part_of_day"]?.jsonPrimitive?.content?.let { PartOfDay.valueOf(it.uppercase()) },
    )
