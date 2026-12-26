package theseus.agent.pipeline

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.slf4j.LoggerFactory
import theseus.agent.core.CoreClient
import theseus.agent.core.CoreUser
import theseus.agent.core.ToolResult
import theseus.agent.dialog.ListReference
import theseus.agent.expense.EXPENSE_TOOL
import theseus.agent.expense.ExpenseAccessRevoked
import theseus.agent.expense.ExpenseFlow
import theseus.agent.expense.ExpenseIntentNormalizer
import theseus.agent.expense.ExpenseLink
import theseus.agent.expense.ExpenseRequest
import theseus.agent.expense.ExpenseRequests
import theseus.agent.expense.awaitsName
import theseus.agent.expense.expenseIntent
import theseus.agent.expense.incomplete
import theseus.agent.expense.mentionedExpenseAccount
import theseus.agent.expense.needsSplitEvidence
import theseus.agent.expense.omittedAccountName
import theseus.agent.expense.requestsAccount
import theseus.agent.expense.withExpenseTurnFacts
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.LlmClient
import theseus.agent.llm.LlmRequest
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall
import theseus.agent.llm.ToolDefinition
import theseus.agent.prompt.PromptBuilder
import theseus.agent.system.AgentStore
import theseus.agent.system.BotReply
import theseus.agent.system.ExpectedAnswer
import theseus.agent.system.NoUsageRecorder
import theseus.agent.system.PendingAction
import theseus.agent.system.ReplyPart
import theseus.agent.system.TopicExpectation
import theseus.agent.system.TopicExpectations
import theseus.agent.system.UsageRecorder
import theseus.agent.system.combineReminderReplies
import theseus.agent.system.value
import theseus.agent.texts.Texts
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * Обработка одного входящего текстового сообщения (v1: один агент с инструментами).
 *
 * 1. Пользователь ищется в core **до** LLM: незнакомый или неактивный chatId — без ответа и без вызова модели.
 * 2. /start, /help и /version отвечают шаблонами без LLM. Остальные запросы получают инструменты core и локального диалога.
 * 3. Вызовы инструментов уходят в core с `userId` в `_meta`. Успех — ответ кодом по шаблону;
 *    ошибка или нераспознанный результат — результат возвращается модели для исправления аргументов.
 *    Текст модели не подтверждает выполнение: без результата core ответ формируется по безопасному шаблону.
 *
 * Поиск кандидатов возвращается модели для выбора цели; списки и итог изменения рендерит код.
 * История и саммари ограничены сессией и бюджетом; критичные действия используют долговечные карточки.
 * Расход каждого ответа модели сохраняется до исполнения инструментов.
 */
@Suppress("TooManyFunctions", "LargeClass") // Граница одного диалогового хода: доступ, контекст, бюджеты и инструменты.
class MessageHandler(
    private val core: CoreClient,
    private val llm: LlmClient,
    private val prompt: PromptBuilder,
    private val renderer: ReplyRenderer,
    private val texts: Texts,
    private val clock: Clock,
    private val maxToolRounds: Int = DEFAULT_MAX_TOOL_ROUNDS,
    private val usage: UsageRecorder = NoUsageRecorder,
    private val actions: ReminderActions? = null,
    private val dialogs: theseus.agent.dialog.DialogStore? = null,
    private val systemCore: theseus.agent.system.SystemCore? = null,
    private val onboarding: theseus.agent.system.Onboarding? = null,
    private val modelContextTokens: Int = DEFAULT_MODEL_CONTEXT,
    private val expenses: ExpenseFlow? = null,
    store: AgentStore? = null,
    private val expenseTrace: ((List<ToolCall>) -> Unit)? = null,
    private val traceSink: ((String) -> Unit)? = null,
) {
    private val log = LoggerFactory.getLogger(MessageHandler::class.java)
    private val toolsLock = Mutex()
    private val dialogue = DialogReplies(texts)
    private val persona = PersonaAnswers(texts)
    private var tools: List<ToolDefinition>? = null
    private val expectations = store?.let(::TopicExpectations)
    private val memory = dialogs?.let { ConversationMemory(it, texts) }
    private val replyTargets = ReplyTargets(core, dialogs, systemCore, renderer, texts, clock)

    /** Текст ответа или `null`, если отвечать не нужно. */
    suspend fun handle(
        chatId: Long,
        text: String,
        eventId: String = UUID.randomUUID().toString(),
    ): String? = handleReply(chatId, text, eventId)?.text

    suspend fun handleReply(
        chatId: Long,
        text: String,
        eventId: String,
        replyMessageId: Long? = null,
        sourceTime: Instant? = null,
    ): BotReply? {
        val budget = TurnBudget(traceSink?.let(::TurnTrace) ?: TurnTrace())
        return try {
            withTimeout(TurnBudget.TIMEOUT_MS) { handleWithinBudget(chatId, text, eventId, replyMessageId, budget, sourceTime) }
        } catch (e: TimeoutCancellationException) {
            budget.trace.stopped("deadline")
            if (budget.mutationStarted) throw theseus.agent.system.UncertainMcpException(e)
            log.info("Обработка остановлена: reason=deadline")
            BotReply(texts.get("reply.budget"))
        }
    }

    private suspend fun handleWithinBudget(
        chatId: Long,
        text: String,
        eventId: String,
        replyMessageId: Long?,
        budget: TurnBudget,
        sourceTime: Instant?,
    ): BotReply? {
        val user = core.findUserByChat(chatId)
        if (user == null || !user.isActive) {
            log.info("Сообщение от неизвестного или неактивного chatId отброшено")
            return null
        }
        return try {
            budget.trace.started(user.id)
            budget.trace.mark("dispatch")
            converse(user, text, eventId, replyMessageId, budget, sourceTime)
        } catch (e: CancellationException) {
            throw e
        } catch (e: theseus.agent.system.UncertainMcpException) {
            throw e
        } catch (_: ExpenseAccessRevoked) {
            BotReply(texts.get("access.revoked"))
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            budget.trace.failed(e)
            log.error("Не удалось обработать сообщение user_id={}, ошибка={}", user.id, e.javaClass.simpleName)
            BotReply(texts.get("reply.failure"))
        }
    }

    private suspend fun converse(
        user: CoreUser,
        text: String,
        eventId: String,
        replyMessageId: Long?,
        budget: TurnBudget,
        sourceTime: Instant?,
    ): BotReply {
        val now = clock.instant()
        budget.trace.mark("history_open")
        val session = dialogs?.open(user.id, user.chatId, now)
        if (session != null) dialogs.append(session.id, user.id, eventId, Role.USER, text, now)
        val reply =
            try {
                dialogue.commandReply(text)?.let(::BotReply)
                    ?: conversation(user, text, eventId, replyMessageId, session, budget, now, sourceTime ?: now)
            } catch (e: BudgetExceeded) {
                budget.trace.stopped(e.reason.name)
                log.info("Обработка остановлена: reason={}, user_id={}", e.reason, user.id)
                BotReply(texts.get("reply.budget"))
            } catch (_: theseus.agent.llm.LlmBudgetException) {
                budget.trace.stopped("model_context")
                log.info("Обработка остановлена: reason=model_context, user_id={}", user.id)
                BotReply(texts.get("reply.budget"))
            }
        budget.trace.mark("history_save")
        if (session != null) dialogs.append(session.id, user.id, eventId, Role.ASSISTANT, reply.text, clock.instant())
        return reply
    }

    @Suppress("ReturnCount") // Недоступная цель и завершённый ход сразу возвращают готовый ответ.
    private suspend fun conversation(
        user: CoreUser,
        text: String,
        eventId: String,
        replyMessageId: Long?,
        session: theseus.agent.dialog.DialogSession?,
        budget: TurnBudget,
        now: Instant,
        sourceTime: Instant,
    ): BotReply {
        budget.trace.mark("context")
        val zone = ZoneId.of(requireNotNull(user.timezone))
        val turn = TurnContext.resolve(user, replyMessageId, session, expenses, replyTargets, expectations, eventId)
        budget.trace.context(turn.target, turn.recentExpense != null)
        (turn.target as? ReplyTarget.Unavailable)?.let { return BotReply(it.text) }
        val topic = explicitTopic(text, expenses)
        val command = ExpenseRequests.parse(text)
        directTopic(user, eventId, text, turn, zone, now, budget)?.let { return it }
        directExpense(user, eventId, text, turn, topic, command, now)?.let { return it }
        directRequest(user, text, eventId, turn, zone, now, budget, sourceTime)?.let { return it }
        val system = prompt.system(user, now)
        val night = NightReminderDates.isNight(sourceTime.atZone(zone))
        val messages = mutableListOf(ChatMessage(Role.SYSTEM, if (night) "$system\n${texts.get("context.reminder_date")}" else system))
        budget.trace.mark("usage_check")
        usage.before(user.id)
        if (session != null) {
            messages +=
                requireNotNull(memory).history(session) { request ->
                    try {
                        complete(user, request, eventId, budget).message.content
                    } catch (_: SummaryUnavailable) {
                        null
                    }
                }
        }
        val toolContext = turnToolsContext(user, turn, text, topic, session, sourceTime)
        messages += userMessage(text, turn, toolContext)
        repeat(maxToolRounds + 1) {
            round(user, messages, zone, now, "$eventId:usage:$it", budget, session, text, toolContext)?.let { return it }
        }
        log.warn("Превышено число раундов инструментов, user_id={}", user.id)
        return BotReply(texts.get("reply.budget"))
    }

    private fun userMessage(
        text: String,
        turn: TurnContext,
        context: ToolContext,
    ): ChatMessage {
        val expenseLink = turn.expenseReply
        val expenseContext =
            (expenseLink ?: context.recentExpense)
                ?.let { expenses?.context(it, texts, expenseLink != null) }
        val topicContext =
            context.topics.explicit
                ?.takeIf { turn.target == ReplyTarget.NoReply }
                ?.let { texts.get(if (it == DialogTopic.EXPENSE) "context.topic_expense" else "context.topic_reminder") }
        return ChatMessage(
            Role.USER,
            listOfNotNull(turn.reference?.context, expenseContext, context.lastReminder, topicContext, text).joinToString("\n\n"),
        )
    }

    private suspend fun directTopic(
        user: CoreUser,
        eventId: String,
        text: String,
        turn: TurnContext,
        zone: ZoneId,
        now: Instant,
        budget: TurnBudget,
    ): BotReply? {
        val pending =
            when (val target = turn.target) {
                is ReplyTarget.TopicReply -> target.expectation ?: return BotReply(texts.get("reply.topic_expired"))
                ReplyTarget.NoReply -> turn.recentEvent?.let { expectations?.recent(user, it) }
                else -> null
            } ?: return null
        val reply =
            when (pending.action) {
                PendingAction.DELETE_ALL -> continueTopic(user, eventId, text, pending, zone, now, budget)
                PendingAction.DELETE_REMINDER -> continueReminderChoice(user, eventId, text, pending, zone, now, budget)
                PendingAction.CREATE_REMINDER -> continueReminderDate(user, eventId, text, pending, zone, now, budget)
            }
        return reply ?: if (turn.target is ReplyTarget.TopicReply) repeatTopicQuestion(pending, now) else null
    }

    private fun repeatTopicQuestion(
        pending: TopicExpectation,
        now: Instant,
    ): BotReply =
        when {
            pending.answer == ExpectedAnswer.DOMAIN -> BotReply(texts.get("reply.clarify_topic"))
            !pending.isCurrent(now) -> BotReply(texts.get("reply.topic_expired"))
            pending.answer == ExpectedAnswer.REMINDER_DATE -> repeatReminderDate(pending)
            else -> repeatReminderChoice(pending)
        }

    private suspend fun directExpense(
        user: CoreUser,
        eventId: String,
        text: String,
        turn: TurnContext,
        topic: DialogTopic?,
        command: ExpenseRequest?,
        now: Instant,
    ): BotReply? {
        val flow = expenses ?: return null
        val expenseLink = turn.expenseReply
        if (command != null) return expenseCommand(flow, user, eventId, turn, command, now)
        if (topic == DialogTopic.REMINDER) {
            return if (expenseLink != null) BotReply(texts.get("reply.reply_conflict")) else null
        }
        if (NEW_ACCOUNT.matches(text)) return flow.askName(now)
        val continuation = expenseLink ?: turn.recentExpense
        return flow.continueAmount(user, eventId, text, continuation)
            ?: flow.correctAmount(user, eventId, text, continuation)
            ?: flow.continueDeleteScope(user, eventId, text, continuation)
            ?: flow.continueChoice(user, eventId, text, continuation)
            ?: flow.continueSplit(user, eventId, text, continuation)
            ?: flow.continueDraft(user, eventId, text, continuation)
    }

    private suspend fun expenseCommand(
        flow: ExpenseFlow,
        user: CoreUser,
        eventId: String,
        turn: TurnContext,
        command: ExpenseRequest,
        now: Instant,
    ): BotReply {
        if (turn.target is ReplyTarget.ReminderReply) return BotReply(texts.get("reply.reply_conflict"))
        val unbound = turn.target == ReplyTarget.NoReply && turn.recentExpense == null
        if (command == ExpenseRequest.DeleteGroup(null) && unbound) {
            val question = BotReply(texts.get("reply.clarify_topic"))
            return expectations?.askDeleteAll(question, now) ?: question
        }
        return flow.directRequest(user, eventId, command, turn.expenseReply, turn.recentExpense, turn.target != ReplyTarget.NoReply, now)
    }

    private suspend fun continueTopic(
        user: CoreUser,
        eventId: String,
        text: String,
        pending: TopicExpectation,
        zone: ZoneId,
        now: Instant,
        budget: TurnBudget,
    ): BotReply? {
        if (pending.answer != ExpectedAnswer.DOMAIN) return null
        val answer = TopicAnswer.parse(text) ?: return null
        if (answer == TopicAnswer.CANCEL) return BotReply(texts.get("reply.topic_cancelled"))
        if (!pending.isCurrent(now)) return BotReply(texts.get("reply.topic_expired"))
        return if (answer == TopicAnswer.REMINDERS) {
            if (actions == null) {
                BotReply(texts.get("reply.unconfirmed"))
            } else {
                executeDirect(user, DELETE_ALL_REMINDERS, eventId, zone, now, budget)
            }
        } else {
            expenses?.directRequest(user, eventId, ExpenseRequest.DeleteGroup(answer.expenseScope), null, null, false, now)
        }
    }

    @Suppress("ReturnCount") // Читаем карточку только после проверки выбора из выданного списка.
    private suspend fun continueReminderChoice(
        user: CoreUser,
        eventId: String,
        text: String,
        pending: TopicExpectation,
        zone: ZoneId,
        now: Instant,
        budget: TurnBudget,
    ): BotReply? {
        if (actions == null || pending.answer != ExpectedAnswer.REMINDER_ID) return null
        if (TopicAnswer.parse(text) == TopicAnswer.CANCEL) return BotReply(texts.get("reply.topic_cancelled"))
        val choice = REMINDER_CHOICE.matchEntire(text)?.groupValues?.get(1) ?: return null
        if (!pending.isCurrent(now)) return BotReply(texts.get("reply.topic_expired"))
        val id = choice.toLongOrNull()
        if (id == null || id !in pending.reminderIds) return repeatReminderChoice(pending)
        val target = replyTargets.load(user, ListReference(id))
        target.unavailable?.let { return BotReply(it) }
        return executeDirect(user, ReminderRequests.delete(id, target.recurring), eventId, zone, now, budget)
    }

    private fun repeatReminderChoice(pending: TopicExpectation): BotReply {
        val reply = BotReply(texts.get("reply.reminder_choice_repeat"))
        return expectations?.withExpectation(reply, pending) ?: reply
    }

    private suspend fun continueReminderDate(
        user: CoreUser,
        eventId: String,
        text: String,
        pending: TopicExpectation,
        zone: ZoneId,
        now: Instant,
        budget: TurnBudget,
    ): BotReply? {
        val draft = pending.reminderDate ?: return null
        if (TopicAnswer.parse(text) == TopicAnswer.CANCEL) return BotReply(texts.get("reply.topic_cancelled"))
        val call = NightReminderDates.select(draft, text)
        if (call == null && !NightReminderDates.isDateAnswer(text)) return null
        return when {
            !pending.isCurrent(now) || draft.timezone != zone.id -> BotReply(texts.get("reply.topic_expired"))
            call == null -> repeatReminderDate(pending)
            else -> executeDirect(user, call, eventId, zone, now, budget)
        }
    }

    private fun repeatReminderDate(pending: TopicExpectation): BotReply {
        val draft = requireNotNull(pending.reminderDate)
        val reply = BotReply(NightReminderDates.question(draft, texts))
        return expectations?.withExpectation(reply, pending) ?: reply
    }

    private fun nightDateReply(
        calls: List<ToolCall>,
        text: String,
        zone: ZoneId,
        sourceTime: Instant,
        now: Instant,
    ): BotReply? {
        val local = sourceTime.atZone(zone)
        val draft = calls.firstNotNullOfOrNull { NightReminderDates.draft(it, text, local) } ?: return null
        if (calls.size != 1) return BotReply(texts.get("reply.reminder_date_batch"))
        return repeatReminderDate(
            TopicExpectation(ExpectedAnswer.REMINDER_DATE, PendingAction.CREATE_REMINDER, now.toString(), reminderDate = draft),
        )
    }

    private suspend fun turnToolsContext(
        user: CoreUser,
        turn: TurnContext,
        text: String,
        explicit: DialogTopic?,
        session: theseus.agent.dialog.DialogSession?,
        sourceTime: Instant,
    ): ToolContext {
        val reply =
            when (turn.target) {
                is ReplyTarget.ExpenseReply -> DialogTopic.EXPENSE
                is ReplyTarget.ReminderReply -> DialogTopic.REMINDER
                else -> null
            }
        val previousTurn = session?.entries.orEmpty().filter { it.eventId == turn.recentEvent }
        val previousQuestion = previousTurn.lastOrNull { it.role == Role.USER }?.content
        val previousTopic = previousQuestion?.let { explicitTopic(it, expenses) }
        val previousAnswer = previousTurn.lastOrNull { it.role == Role.ASSISTANT }?.content
        val continuation = reminderContinuation(text, previousTopic, previousAnswer)
        val previous =
            when {
                turn.recentExpense != null -> DialogTopic.EXPENSE
                previousTopic == DialogTopic.REMINDER -> DialogTopic.REMINDER
                turn.recentEvent?.let { actions?.recentReply(user, it) } != null -> DialogTopic.REMINDER
                else -> null
            }
        return ToolContext(
            turn.reference,
            CreationGuard(text, session?.entries.orEmpty(), texts.get("reply.created")),
            turn.expenseReply,
            sourceTime,
            TurnTopics(reply, explicit, continuation, previous),
            turn.recentExpense,
            if (turn.target == ReplyTarget.NoReply && expenses != null) {
                lastReminder(user, session)
            } else {
                null
            },
        )
    }

    private suspend fun lastReminder(
        user: CoreUser,
        session: theseus.agent.dialog.DialogSession?,
    ): String? {
        val events =
            session
                ?.entries
                .orEmpty()
                .asReversed()
                .filter { it.role == Role.ASSISTANT }
                .mapNotNull { it.eventId }
                .distinct()
                .take(10)
        val saved = actions?.lastReminder(user, events) ?: return null
        return texts.get("context.last_reminder", mapOf("data" to saved.toString()))
    }

    private fun reminderContinuation(
        text: String,
        previous: DialogTopic?,
        answer: String?,
    ): DialogTopic? =
        DialogTopic.REMINDER.takeIf {
            previous == DialogTopic.REMINDER &&
                answer in setOf(texts.get("reply.clarify"), texts.get("reply.missing_time")) &&
                ReminderRequests.isTimeAnswer(text)
        }

    private suspend fun directRequest(
        user: CoreUser,
        text: String,
        eventId: String,
        turn: TurnContext,
        zone: ZoneId,
        now: Instant,
        budget: TurnBudget,
        sourceTime: Instant,
    ): BotReply? {
        val reference = turn.reference
        return when {
            turn.target == ReplyTarget.NoReply -> {
                val series =
                    if (SERIES_DELETE_ANSWER.matches(text)) {
                        continueSeriesDelete(user, eventId, turn.recentEvent, zone, now, budget)
                    } else {
                        null
                    }
                series ?: ReminderRequests.create(text)?.let {
                    nightDateReply(listOf(it), text, zone, sourceTime, now) ?: executeDirect(user, it, eventId, zone, now, budget)
                }
                    ?: namedDelete(user, text, eventId, zone, now, budget)
            }
            reference?.id != null && actions != null -> {
                val scope = ReminderRequests.deleteScope(text) ?: return null
                if (reference.recurring && scope.isEmpty()) {
                    val question = texts.get("reply.delete_reply_scope")
                    reference.card?.let { (_, card) -> recordQuotedView(user, "$eventId:direct", question, card, reference, now) }
                    BotReply(question)
                } else {
                    executeDirect(user, ReminderRequests.delete(reference.id, reference.recurring), eventId, zone, now, budget)
                }
            }
            else -> null
        }
    }

    @Suppress("ReturnCount") // Продолжается только актуальный вопрос с проверенной целью.
    private suspend fun continueSeriesDelete(
        user: CoreUser,
        eventId: String,
        previous: String?,
        zone: ZoneId,
        now: Instant,
        budget: TurnBudget,
    ): BotReply? {
        val view = previous?.let { actions?.recentReply(user, it) } ?: return null
        val expected = view[SERIES_DELETE_EXPECTATION] as? JsonObject ?: return null
        val id = expected.numericId("reminder_id") ?: return null
        val askedAt = Instant.parse(expected.value("created_at"))
        if (now < askedAt || now >= askedAt.plus(SERIES_DELETE_TTL)) return BotReply(texts.get("reply.topic_expired"))
        val target = replyTargets.load(user, ListReference(id))
        target.unavailable?.let { return BotReply(it) }
        if (!target.recurring) return BotReply(texts.get("reply.reply_unavailable"))
        return executeDirect(user, ReminderRequests.delete(id, true), eventId, zone, now, budget)
    }

    private suspend fun namedDelete(
        user: CoreUser,
        text: String,
        eventId: String,
        zone: ZoneId,
        now: Instant,
        budget: TurnBudget,
    ): BotReply? {
        val matches = namedDeleteMatches(user, text)
        if (matches.size > 1) return askReminderChoice(matches, zone, now)
        val id = matches.singleOrNull()?.takeIf { it.value("kind") == "one_time" }?.numericId("id") ?: return null
        return executeDirect(user, ReminderRequests.delete(id, false), eventId, zone, now, budget)
    }

    private suspend fun namedDeleteMatches(
        user: CoreUser,
        text: String,
    ): List<JsonObject> {
        val query = namedDeleteQuery(text)?.takeIf { actions != null } ?: return emptyList()
        val args =
            buildJsonObject {
                put("query", query)
                put("include_done", true)
            }
        val result = core.callTool(user.id, "find_reminders", args)
        if (result.isError) return emptyList()
        val data = Json.parseToJsonElement(result.text).jsonObject
        if (data.value("truncated") == "true") return emptyList()
        val phrase = query.split(Regex("""(?U)\s+""")).joinToString("""\s+""", transform = Regex::escape)
        val titleMatch = Regex("""(?iU)(?<![\p{L}\p{N}])$phrase(?![\p{L}\p{N}])""")
        return reminderCandidates(data).filter { titleMatch.containsMatchIn(it.value("text")) }
    }

    private fun askReminderChoice(
        candidates: List<JsonObject>,
        zone: ZoneId,
        now: Instant,
    ): BotReply? {
        if (actions == null || expectations == null) return null
        val choices = renderer.choices(candidates, zone, now, "reply.reminder_delete_choice")
        if (choices.ids.size < 2) return null
        return expectations.askReminderDelete(BotReply(choices.text), choices.ids, now)
    }

    private suspend fun executeDirect(
        user: CoreUser,
        call: ToolCall,
        eventId: String,
        zone: ZoneId,
        now: Instant,
        budget: TurnBudget,
    ): BotReply {
        budget.trace.selected(call, null)
        budget.mutationStarted = true
        val result = execute(user, call, "$eventId:direct")
        budget.trace.outcome(result)
        return result.reply ?: BotReply(render(call, result, null, zone, now) ?: texts.get("reply.unconfirmed"))
    }

    private suspend fun complete(
        user: CoreUser,
        request: LlmRequest,
        key: String,
        budget: TurnBudget,
    ): theseus.agent.llm.LlmResponse {
        val contextual =
            if (request.role == "summary") {
                request.copy(
                    messages =
                        request.messages.mapIndexed { index, message ->
                            if (index ==
                                0
                            ) {
                                message.copy(content = message.content + "\n" + prompt.context(user, clock.instant()))
                            } else {
                                message
                            }
                        },
                )
            } else {
                request
            }
        budget.trace.mark("context_budget")
        budget.request(contextual, minOf(MAX_INPUT_TOKENS, modelContextTokens - contextual.maxOutputTokens))
        budget.trace.model(request.role, contextual.messages.size)
        val response =
            try {
                llm.complete(contextual)
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                // Ошибка генерации саммари не закрывает обычный диалог; ошибка учёта usage ниже не подавляется.
                throw if (request.role == "summary") SummaryUnavailable(e) else e
            }
        budget.trace.mark("usage_record")
        usage.record(user.id, "$key:${UUID.randomUUID()}", response.copy(role = request.role))
        return response
    }

    /** Один вызов модели. Возвращает ответ пользователю или `null`, если результаты инструментов ушли модели. */
    @Suppress("CyclomaticComplexMethod") // Развилки хода для напоминаний, общих расходов и системных ответов.
    private suspend fun round(
        user: CoreUser,
        messages: MutableList<ChatMessage>,
        zone: ZoneId,
        now: Instant,
        usageKey: String,
        budget: TurnBudget,
        session: theseus.agent.dialog.DialogSession?,
        question: String,
        toolContext: ToolContext,
    ): BotReply? {
        val reference = toolContext.reference
        val definitions = prepareTurnTools(user, messages, toolContext, question, budget)
        val response = complete(user, LlmRequest(messages.toList(), definitions), usageKey, budget)
        log.debug("LLM ответила моделью {}, usage={}", response.model, response.usage)
        val raw = response.message.toolCalls
        val corrected = expenses?.corrections(user, raw, toolContext.expenseLink, question) ?: raw
        val calls = toolContext.normalizeExpenses(corrected, question)
        if (calls.any { it.name == EXPENSE_TOOL }) expenseTrace?.invoke(calls)
        val retry = retryHint(calls, toolContext, question, budget, response.message.content)
        if (retry == null) rejectMixedCalls(calls, toolContext, question, budget)?.let { return it }
        return when {
            retry != null -> {
                toolContext.retried = true
                budget.trace.stopped(retry)
                addExpenseContext(messages, texts.get(retry))
                null
            }
            calls.singleOrNull()?.let(dialogue::approvedTopic) in TOPIC_CLARIFICATIONS -> clarification(toolContext)
            reference == null && expenses != null && calls.singleOrNull()?.name == EXPENSE_TOOL -> {
                budget.tools(raw, maxToolRounds)
                val call = calls.single()
                budget.trace.selected(call, null, expenses.intentTool.approvedAction(call))
                expenses.dispatch(
                    user,
                    usageKey,
                    calls,
                    toolContext.expenseLink,
                    toolContext.sourceTime,
                    question,
                    toolContext.recentExpense,
                )
            }
            calls.isEmpty() -> finishWithoutTools(user, budget)
            reference != null && calls.any { !reference.allows(it, question) } -> {
                calls.firstNotNullOf { call -> reference.rejection(call, question)?.let { call to it } }.let { (call, reason) ->
                    budget.trace.rejected(call, reason)
                }
                replyConflict(reference)
            }
            calls.any { call ->
                definitions.none { it.name == call.name } && (call.name != "get_reminder" || reference?.card == null)
            } -> clarification(toolContext)
            calls.singleOrNull()?.let(dialogue::approvedTopic) == "show_reminder" ->
                if (CHANGE_REQUEST.containsMatchIn(question)) {
                    BotReply(texts.get("reply.clarify"))
                } else {
                    showReplyView(user, usageKey, budget, toolContext, calls)
                }
            else -> {
                val reply = toolRound(user, messages, zone, now, usageKey, budget, session, question, toolContext, response.message)
                if (reply == null) {
                    toolContext.reminderRound = true
                    toolContext.userWithoutCategories?.let { messages[messages.indexOfLast { m -> m.role == Role.USER }] = it }
                    toolContext.userWithoutCategories = null
                }
                reply
            }
        }
    }

    private fun retryHint(
        calls: List<ToolCall>,
        context: ToolContext,
        question: String,
        budget: TurnBudget,
        content: String?,
    ): String? {
        if (budget.mutationStarted || context.retried) return null
        if (expenses == null || context.reference != null || context.reminderRound) return null
        if (ReminderRequests.isCommand(question) || context.topics.continuation != null) return null
        return clarificationRetry(calls.singleOrNull(), context, question)
            ?: when {
                expenses.intentTool.rejectsCreate(calls, question, context.naming(clock.instant())) -> "context.expense_create_retry"
                else -> interpretationRetry(calls, context, question, content)
            }
    }

    private fun clarificationRetry(
        call: ToolCall?,
        context: ToolContext,
        question: String,
    ): String? =
        when {
            call?.let(dialogue::approvedTopic) !in TOPIC_CLARIFICATIONS -> null
            context.expenseLink?.account != null && REPLY_PURCHASE.containsMatchIn(question) -> "context.expense_reply_retry"
            context.expenseTargetHint -> "context.expense_tool_retry"
            PAYMENT.containsMatchIn(question) || PRICE.containsMatchIn(question) -> "context.expense_partial"
            else -> null
        }

    private fun interpretationRetry(
        calls: List<ToolCall>,
        context: ToolContext,
        question: String,
        content: String?,
    ): String? {
        val call = calls.singleOrNull()
        val intent = call?.expenseIntent()
        return when {
            calls.isEmpty() -> missingToolHint(context, question, content)
            intent?.needsSplitEvidence(question) == true -> "context.expense_split_retry"
            context.expenseLink?.view == "report" &&
                calls.size > 1 &&
                calls.all { it.expenseIntent()?.action == "edit_purchase" } -> "context.expense_repeat"
            call?.name == EXPENSE_TOOL && (intent == null || intent.incomplete(question)) -> "context.expense_invalid"
            intent?.omittedAccountName(question) == true -> "context.expense_name_retry"
            requestsAccount(question) &&
                intent?.action in setOf("purchase", "accounts", "view") &&
                intent?.names?.isNotEmpty() == true -> "context.expense_group"
            else -> null
        }
    }

    private fun missingToolHint(
        context: ToolContext,
        question: String,
        content: String?,
    ): String? =
        when {
            content.isNullOrBlank() -> "context.empty_response"
            context.expenseTargetHint ||
                context.topics.preferred == DialogTopic.EXPENSE &&
                expenses?.requestsChange(question) == true -> "context.expense_tool_retry"
            else -> null
        }

    private fun rejectMixedCalls(
        calls: List<ToolCall>,
        context: ToolContext,
        question: String,
        budget: TurnBudget,
    ): BotReply? {
        val names = calls.map { it.name }
        val topics = calls.mapNotNull(dialogue::approvedTopic)
        val reminderCalls = names.any { it in TurnTools.reminderNames || it == "resolve_reference" }
        val invalidDialogue = calls.size > 1 && calls.count { it.name == DialogReplies.TOOL_NAME } != topics.size
        val mixed = TurnTools.isMixed(names) || (reminderCalls && topics.any { it in TOPIC_CLARIFICATIONS })
        val groundedExpense = groundedExpense(calls, context, question)
        val conflict = !groundedExpense && hasTopicConflict(context, reminderCalls, EXPENSE_TOOL in names, topics)
        val ungrounded = expenses != null && ungroundedChange(calls, context, question)
        val invalidPackage = invalidDialogue || mixed
        if (!invalidPackage && !conflict && !ungrounded) return null
        budget.trace.stopped(if (ungrounded) "ungrounded_change" else "mixed_domains")
        return clarification(context)
    }

    private fun groundedExpense(
        calls: List<ToolCall>,
        context: ToolContext,
        question: String,
    ): Boolean {
        val call = calls.singleOrNull() ?: return false
        return context.topics.current == null && call.name == EXPENSE_TOOL && expenses?.intentTool?.groundedPreview(call, question) == true
    }

    private fun hasTopicConflict(
        context: ToolContext,
        reminderCalls: Boolean,
        expenseCalls: Boolean,
        topics: List<String>,
    ): Boolean {
        val reminderReply = topics.any { it in REMINDER_TOPICS }
        val expenseReply = "clarify_expense" in topics
        return when (context.topics.preferred) {
            DialogTopic.EXPENSE -> reminderCalls || reminderReply
            DialogTopic.REMINDER -> expenseCalls || expenseReply
            null -> expenses != null && !context.reminderRound && context.topics.previous == null && (reminderReply || expenseReply)
        }
    }

    private fun ungroundedChange(
        calls: List<ToolCall>,
        context: ToolContext,
        question: String,
    ): Boolean {
        if (context.reference != null) return false
        val topics = context.topics
        val expenseChange = topics.current == DialogTopic.EXPENSE && expenses?.requestsChange(question) == true
        val reminderChange =
            ReminderRequests.requestsChange(question) ||
                context.reminderRound &&
                ReminderRequests.requestsCreation(question)
        val reminderCreation = ReminderRequests.requestsCreation(question) && !ReminderRequests.isTimeAnswer(question)
        return calls.any { call ->
            when (call.name) {
                "create_reminder" -> topics.continuation == null && !reminderCreation
                in TARGET_CHANGES -> !reminderChange
                EXPENSE_TOOL -> !expenseChange && !groundedExpenseRequest(call, context, question)
                else -> false
            }
        }
    }

    private fun groundedExpenseRequest(
        call: ToolCall,
        context: ToolContext,
        question: String,
    ): Boolean {
        val flow = expenses ?: return false
        return flow.intentTool.approvedAction(call) in EXPENSE_UNRESTRICTED ||
            flow.intentTool.groundedPreview(call, question) ||
            context.topics.current == null &&
            flow.editsRecentEntry(call, question, context.recentExpense)
    }

    private fun replyConflict(reference: ReplyReference): BotReply {
        val key =
            when {
                reference.items.isNotEmpty() -> "reply.reply_list"
                reference.id == null -> "reply.reply_missing"
                else -> "reply.reply_conflict"
            }
        return BotReply(texts.get(key))
    }

    private suspend fun prepareTurnTools(
        user: CoreUser,
        messages: MutableList<ChatMessage>,
        toolContext: ToolContext,
        question: String,
        budget: TurnBudget,
    ): List<ToolDefinition> {
        budget.trace.mark("context_tools")
        val reference = toolContext.reference
        val expenseReply = toolContext.expenseLink != null
        val definitions =
            TurnTools.definitions(
                tools(),
                expenses?.intentTool?.definition(),
                reference,
                expenseReply,
                toolContext.reminderRound,
            )
        budget.trace.toolSet(
            definitions.any { it.name == EXPENSE_TOOL },
            definitions.any { it.name in TurnTools.reminderNames },
        )
        if (reference == null && !toolContext.reminderRound) {
            expenses?.let { addCategoryContext(it, user, messages, toolContext, question, definitions) }
        }
        fitHistory(messages, definitions)
        return definitions
    }

    private fun clarification(context: ToolContext): BotReply =
        BotReply(
            texts.get(
                when {
                    context.topics.preferred == DialogTopic.EXPENSE -> "reply.clarify_expense"
                    context.topics.preferred == DialogTopic.REMINDER || context.reference?.isMissing == false -> "reply.clarify"
                    else -> "reply.clarify_topic"
                },
            ),
        ).let { reply ->
            if (context.topics.preferred ==
                DialogTopic.EXPENSE
            ) {
                expenses?.rememberClarification(reply, context.expenseLink ?: context.recentExpense) ?: reply
            } else {
                reply
            }
        }

    private suspend fun showReplyView(
        user: CoreUser,
        usageKey: String,
        budget: TurnBudget,
        toolContext: ToolContext,
        calls: List<ToolCall>,
    ): BotReply {
        budget.tools(calls, maxToolRounds)
        toolContext.view?.let { (text, result) ->
            recordQuotedView(user, usageKey, text, result, toolContext.reference)
            return BotReply(text)
        }
        return BotReply(texts.get("reply.unclassified"))
    }

    private fun finishWithoutTools(
        user: CoreUser,
        budget: TurnBudget,
    ): BotReply {
        budget.trace.stopped("no_tool")
        log.info("Ответ модели без вызова инструмента, user_id={}", user.id)
        return BotReply(texts.get(if (budget.mutationStarted) "reply.unconfirmed" else "reply.unclassified"))
    }

    @Suppress("ReturnCount") // Неоднозначные действия останавливаем до обращения к core.
    private suspend fun toolRound(
        user: CoreUser,
        messages: MutableList<ChatMessage>,
        zone: ZoneId,
        now: Instant,
        usageKey: String,
        budget: TurnBudget,
        session: theseus.agent.dialog.DialogSession?,
        question: String,
        toolContext: ToolContext,
        message: ChatMessage,
    ): BotReply? {
        val calls = message.toolCalls
        calls.forEach { budget.trace.selected(it, dialogue.approvedTopic(it)) }
        budget.trace.mark("tool_budget")
        budget.tools(calls, maxToolRounds)
        toolContext.creationGuard.rejection(calls)?.let { reason ->
            budget.trace.rejected(calls.first { it.name == "create_reminder" }, reason)
            return BotReply(texts.get("reply.create_clarify"))
        }
        // Генерация о себе требует отдельного обращения; смешанный ответ не должен терять уже исполненное изменение.
        if (calls.any(::isAbout) && calls.any { it.name != DialogReplies.TOOL_NAME }) throw BudgetExceeded(StopReason.MIXED_PERSONA)
        messages += message
        val rawResults = toolContext.rawResults
        val candidates = candidateResult(messages, rawResults)
        if (ToolResultContext.incompleteSelection(rawResults.values, calls)) return BotReply(texts.get("reply.search_truncated"))
        targetChoice(calls, toolContext.reference, question, candidates, zone, now)?.let { return it }
        val dateWording =
            if (toolContext.topics.continuation == DialogTopic.REMINDER) {
                val previous = session?.entries.orEmpty().lastOrNull { it.role == Role.USER }
                "$question ${previous?.content.orEmpty()}"
            } else {
                question
            }
        nightDateReply(calls, dateWording, zone, toolContext.sourceTime, now)?.let { return it }
        val results =
            calls.mapIndexed { index, call ->
                budget.trace.executing(call)
                if (call.name in TARGET_CHANGES || call.name == "create_reminder") budget.mutationStarted = true
                val execution = executeCall(user, call, "$usageKey:tool:$index", session, question, budget, messages, toolContext)
                budget.trace.outcome(execution, index + 1)
                if (call.name == "list_reminders" &&
                    execution.result?.isError == false
                ) {
                    memory?.rememberList(session, execution.result.text)
                }
                call to execution
            }
        val rendered =
            results.map { (call, execution) ->
                budget.trace.mark("render")
                render(call, execution, candidates, zone, now)
            }
        return finishToolRound(user, usageKey, messages, toolContext, results, rendered, question)
    }

    private fun targetChoice(
        calls: List<ToolCall>,
        reference: ReplyReference?,
        question: String,
        candidates: String?,
        zone: ZoneId,
        now: Instant,
    ): BotReply? {
        val multipleChanges = calls.count { it.name in TARGET_CHANGES } > 1
        val asksChoice = multipleChanges || calls.singleOrNull()?.let(dialogue::approvedTopic) == "choose_reminder"
        if (!asksChoice) return null
        val namedDeletion = namedDeleteQuery(question) != null && !ReminderRequests.requestsCreation(question)
        val deletionChoice =
            if (reference == null && namedDeletion) {
                val data = candidates?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
                askReminderChoice(reminderCandidates(data), zone, now)
            } else {
                null
            }
        return deletionChoice ?: if (multipleChanges) BotReply(renderer.choices(candidates, zone, now)) else null
    }

    @Suppress("ReturnCount") // Чтение возвращается модели либо завершается уточнением.
    private suspend fun finishToolRound(
        user: CoreUser,
        usageKey: String,
        messages: MutableList<ChatMessage>,
        toolContext: ToolContext,
        results: List<Pair<ToolCall, ReminderExecution>>,
        rendered: List<String?>,
        question: String,
    ): BotReply? {
        val viewResult =
            results
                .singleOrNull()
                ?.takeIf { it.first.name == "get_reminder" }
                ?.second
                ?.result
        val viewText = rendered.singleOrNull()
        if (viewResult?.isError == false && viewText != null) {
            if (toolContext.reference?.id != null) {
                toolContext.view = viewText to viewResult
                val call = results.single().first
                val context = texts.get("context.reply_view")
                messages += ChatMessage(Role.TOOL, context, toolCallId = call.id)
                return null
            }
            if (CHANGE_REQUEST.containsMatchIn(question)) {
                return BotReply(texts.get("reply.clarify"))
            }
            actions?.recordReplyView(user, usageKey, viewText, viewResult)
        }
        val listResult =
            results
                .singleOrNull()
                ?.takeIf { it.first.name == "list_reminders" }
                ?.second
                ?.result
        if (listResult?.isError == false && viewText != null) {
            recordList(user, usageKey, viewText, memory?.listReferences(listResult.text).orEmpty())
        }
        val topic = results.singleOrNull()?.first?.let(dialogue::approvedTopic)
        if (topic in LINKED_CLARIFICATIONS && viewText != null) {
            toolContext.view?.let { (_, card) -> recordQuotedView(user, usageKey, viewText, card, toolContext.reference) }
        }
        val renderedReplies = rendered.filterNotNull()
        log.info("Обработаны инструменты, user_id={}, calls={}, rendered={}", user.id, results.size, renderedReplies.size)
        return if (renderedReplies.isNotEmpty()) {
            // Не терять уже выполненные действия и не предлагать модели повторить их при частичном успехе.
            renderParts(usageKey, results, rendered)
        } else {
            results.forEach { (call, result) ->
                val raw = requireNotNull(result.result).text
                toolContext.rawResults[call.id] = raw
                messages += ChatMessage(Role.TOOL, ToolResultContext.compact(call.name, raw), toolCallId = call.id)
            }
            null
        }
    }

    private suspend fun recordList(
        user: CoreUser,
        key: String,
        text: String,
        refs: List<ListReference>,
    ) {
        if (refs.isEmpty()) return
        actions?.recordReplyView(user, key, text, replyListView(refs))
    }

    private fun replyListView(refs: List<ListReference>): JsonObject =
        buildJsonObject {
            put("references", Json.encodeToJsonElement(ListSerializer(ListReference.serializer()), refs))
        }

    private suspend fun recordQuotedView(
        user: CoreUser,
        key: String,
        text: String,
        card: ToolResult,
        reference: ReplyReference?,
        seriesDeleteAskedAt: Instant? = null,
    ) {
        val occurrence = reference?.occurrence
        val view =
            if (occurrence == null) {
                Json.parseToJsonElement(card.text).jsonObject
            } else {
                replyListView(listOf(ListReference(requireNotNull(reference.id), occurrence)))
            }
        val data =
            if (seriesDeleteAskedAt == null) {
                view
            } else {
                buildJsonObject {
                    view.forEach { (field, value) -> put(field, value) }
                    putJsonObject(SERIES_DELETE_EXPECTATION) {
                        put("reminder_id", requireNotNull(reference?.id))
                        put("created_at", seriesDeleteAskedAt.toString())
                    }
                }
            }
        actions?.recordReplyView(user, key, text, data)
    }

    private fun candidateResult(
        messages: List<ChatMessage>,
        rawResults: Map<String, String>,
    ): String? {
        val candidate = messages.lastOrNull { it.role == Role.TOOL && it.content?.contains("\"candidates\"") == true }
        return candidate?.toolCallId?.let(rawResults::get) ?: candidate?.content
    }

    /** Старую текстовую историю можно убрать; текущий ввод, reply и цепочки инструментов сохраняются целиком. */
    private fun fitHistory(
        messages: MutableList<ChatMessage>,
        definitions: List<ToolDefinition>,
    ) {
        val limit = minOf(MAX_INPUT_TOKENS, modelContextTokens - OUTPUT_TOKENS)
        while (!theseus.agent.llm.ContextBudget
                .fits(LlmRequest(messages, definitions), limit) &&
            messages.indexOfLast { it.role == Role.USER } > 1
        ) {
            val removed = messages.removeAt(1)
            if (removed.role == Role.USER && messages.getOrNull(1)?.role == Role.ASSISTANT) messages.removeAt(1)
        }
    }

    private fun isAbout(call: ToolCall): Boolean =
        call.name == DialogReplies.TOOL_NAME &&
            runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull() ==
            Json.parseToJsonElement("{\"topic\":\"about\"}")

    private fun renderParts(
        usageKey: String,
        results: List<Pair<ToolCall, ReminderExecution>>,
        rendered: List<String?>,
    ): BotReply {
        val parts =
            rendered.mapIndexedNotNull { index, text ->
                text?.let {
                    val buttons =
                        results[index]
                            .second.reply
                            ?.buttons
                            .orEmpty()
                    ReplyPart(BotReply(it, buttons), "$usageKey:tool:$index")
                }
            }
        val complete = if (parts.size == results.size) parts else parts + ReplyPart(BotReply(texts.get("reply.unconfirmed")))
        return combineReminderReplies(complete)
    }

    private suspend fun executeCall(
        user: CoreUser,
        call: ToolCall,
        key: String,
        session: theseus.agent.dialog.DialogSession?,
        question: String,
        budget: TurnBudget,
        messages: List<ChatMessage>,
        toolContext: ToolContext,
    ): ReminderExecution {
        val reference = toolContext.reference
        if (call.name == "resolve_reference" && memory != null) {
            val args =
                runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull()
                    ?: return ReminderExecution(ToolResult(texts.get("tool.invalid_json"), true))
            if (reference == null) return memory.resolve(session, args)
            return resolveQuotedItem(user, reference, args, toolContext, question)
        }
        if (call.name == "find_reminders" && reference?.isMissing == true) {
            return findUnboundTarget(user, call, key, question)
        }
        if (call.name == "get_reminder" && reference?.card != null) {
            return ReminderExecution(reference.card.second)
        }
        if (!isAbout(call)) {
            val anchored = reference?.withOneTimeMoveSource(call) ?: call
            return execute(user, ReminderRequests.normalizeRelativeDate(anchored, question), key)
        }
        val instructions =
            listOf("persona/siri.md", "prompts/persona-answer.md", "persona/siri-facts.md")
                .joinToString(
                    "\n",
                ) { PromptBuilder.stripComments(Texts.resourceText(it)) } + "\n" + texts.get("reply.capabilities") + "\n" +
                prompt.context(user, clock.instant())
        val answer =
            complete(
                user,
                LlmRequest(
                    listOf(
                        ChatMessage(Role.SYSTEM, instructions),
                    ) +
                        messages
                            .drop(1)
                            .takeWhile { it.role != Role.TOOL && it.toolCalls.isEmpty() }
                            .filter { it.role in setOf(Role.USER, Role.ASSISTANT) }
                            .takeLast(PERSONA_HISTORY_MESSAGES)
                            .let { history ->
                                if (history.lastOrNull()?.role == Role.USER) history else history + ChatMessage(Role.USER, question)
                            },
                    emptyList(),
                ),
                "$key:persona",
                budget,
            ).message
        return ReminderExecution(null, BotReply(persona.render(answer)))
    }

    private suspend fun resolveQuotedItem(
        user: CoreUser,
        reference: ReplyReference,
        args: JsonObject,
        toolContext: ToolContext,
        question: String,
    ): ReminderExecution {
        val number = args.numericId("number")?.takeIf { it in 1..reference.items.size.toLong() }
        val item =
            number?.let { reference.items[it.toInt() - 1] }
                ?: return ReminderExecution(null, BotReply(texts.get("reply.reply_list")))
        if (quotedNumber(question) != number) {
            return ReminderExecution(null, BotReply(texts.get("reply.reply_list")))
        }
        val selected = replyTargets.load(user, item)
        selected.unavailable?.let { return ReminderExecution(null, BotReply(it)) }
        toolContext.reference = selected
        toolContext.view = selected.card
        return ReminderExecution(ToolResult(selected.context, false))
    }

    private suspend fun findUnboundTarget(
        user: CoreUser,
        call: ToolCall,
        key: String,
        question: String,
    ): ReminderExecution {
        val args = runCatching { Json.parseToJsonElement(call.argumentsJson).jsonObject }.getOrNull()
        val query = (args?.get("query") as? JsonPrimitive)?.content.orEmpty().trim()
        if (query.isBlank() || unboundReminderName(question)?.contains(query, ignoreCase = true) != true) {
            return ReminderExecution(null, BotReply(texts.get("reply.reply_missing")))
        }
        val result = execute(user, call, key).result ?: return ReminderExecution(null, BotReply(texts.get("reply.reply_missing")))
        if (result.isError) return ReminderExecution(result)
        val data = Json.parseToJsonElement(result.text).jsonObject
        val candidates = (data["candidates"] as? JsonArray).orEmpty().take(5)
        val preview = JsonObject(mapOf("candidates" to JsonArray(candidates))).toString()
        val refs = memory?.listReferences(preview).orEmpty().map { it.copy(confirmationRequired = true) }
        val rendered = renderer.render("find_reminders", preview, ZoneId.of(requireNotNull(user.timezone)), clock.instant())
        val text = if (refs.isEmpty()) texts.get("reply.error.not_found") else texts.get("reply.reply_candidates") + "\n" + rendered
        recordList(user, key, text, refs)
        return ReminderExecution(null, BotReply(text))
    }

    private fun render(
        call: ToolCall,
        execution: ReminderExecution,
        candidates: String?,
        zone: ZoneId,
        now: Instant,
    ): String? {
        val result = execution.result
        return when {
            execution.reply != null -> execution.reply.text
            result == null -> null
            result.isError -> renderer.error(result.text)
            call.name in setOf("find_reminders", "resolve_reference") -> null
            call.name == DialogReplies.TOOL_NAME ->
                if (result.text == texts.get("reply.choose_reminder")) renderer.choices(candidates, zone, now) else result.text
            else -> renderer.render(call.name, result.text, zone, now)
        }
    }

    private suspend fun execute(
        user: CoreUser,
        call: ToolCall,
        eventKey: String,
    ): ReminderExecution {
        val arguments =
            runCatching { Json.parseToJsonElement(call.argumentsJson.ifBlank { "{}" }).jsonObject }.getOrNull()
                ?: return if (call.name == DialogReplies.TOOL_NAME) {
                    ReminderExecution(null, BotReply(texts.get("reply.unclassified")))
                } else {
                    ReminderExecution(ToolResult(texts.get("tool.invalid_json"), isError = true))
                }
        return if (call.name == DialogReplies.TOOL_NAME) {
            if (arguments == Json.parseToJsonElement("{\"topic\":\"change_timezone\"}").jsonObject) {
                return ReminderExecution(null, onboarding?.startChange(user) ?: BotReply(texts.get("timezone.choose")))
            }
            val result = dialogue.execute(arguments, user)
            if (result.isError) {
                ReminderExecution(null, BotReply(texts.get("reply.unclassified")))
            } else {
                ReminderExecution(result)
            }
        } else {
            actions?.execute(user, call.name, arguments, eventKey)
                ?: ReminderExecution(core.callTool(user.id, call.name, arguments))
        }
    }

    private suspend fun tools(): List<ToolDefinition> =
        toolsLock.withLock {
            tools
                ?: (
                    core.listTools().filter { it.name in TurnTools.reminderNames }.map {
                        TurnTools.compact(
                            ToolDefinition(
                                it.name,
                                it.description,
                                it.inputSchema,
                            ),
                        )
                    } +
                        dialogue.definition + listOfNotNull(memory?.referenceTool)
                ).also { tools = it }
        }

    private class ToolContext(
        var reference: ReplyReference?,
        val creationGuard: CreationGuard,
        val expenseLink: ExpenseLink?,
        val sourceTime: Instant,
        val topics: TurnTopics,
        val recentExpense: ExpenseLink?,
        val lastReminder: String?,
    ) {
        val rawResults = mutableMapOf<String, String>()
        var view: Pair<String, ToolResult>? = reference?.card
        var reminderRound = false

        fun naming(now: Instant) = (expenseLink ?: recentExpense).awaitsName(now)

        var retried = false
        var singleAccount = false
        var expenseTargetHint = false
        var expenseAccounts: List<JsonObject> = emptyList()
        var mentionedExpenseAccount: String? = null
        var expenseCategoriesLoaded = false
        var userWithoutCategories: ChatMessage? = null

        fun normalizeExpenses(
            calls: List<ToolCall>,
            text: String,
        ): List<ToolCall> =
            ExpenseIntentNormalizer.merge(calls, singleAccount).map {
                it.withExpenseTurnFacts(text, mentionedExpenseAccount, expenseAccounts)
            }
    }

    private fun addExpenseContext(
        messages: MutableList<ChatMessage>,
        context: String,
    ) {
        val index = messages.indexOfLast { it.role == Role.USER }
        val current = messages[index]
        messages[index] = current.copy(content = current.content.orEmpty() + "\n\n" + context)
    }

    private suspend fun addCategoryContext(
        flow: ExpenseFlow,
        user: CoreUser,
        messages: MutableList<ChatMessage>,
        context: ToolContext,
        question: String,
        definitions: List<ToolDefinition>,
    ) {
        if (context.expenseCategoriesLoaded) return
        context.expenseCategoriesLoaded = true
        val categories = flow.categoryContext(user, context.expenseLink) ?: return
        context.singleAccount = categories.size == 1
        context.expenseAccounts = categories.map { it.jsonObject }
        val mentioned =
            if (context.expenseLink == null && context.topics.current != DialogTopic.REMINDER && !ReminderRequests.isCommand(question)) {
                mentionedExpenseAccount(question, context.expenseAccounts)
            } else {
                null
            }
        context.expenseTargetHint = mentioned != null && (flow.requestsChange(question) || question.any { it.isDigit() })
        context.mentionedExpenseAccount = mentioned
        val index = messages.lastIndex
        val current = messages[index]
        val limit = minOf(MAX_INPUT_TOKENS, modelContextTokens - OUTPUT_TOKENS)
        for (size in categories.size downTo 0) {
            val data =
                buildJsonObject {
                    put("active_accounts", JsonArray(categories.take(size)))
                    mentioned?.let { put("mentioned_account", it) }
                    if (size != categories.size) put("incomplete", true)
                }
            val hint = texts.get("context.expense_categories", mapOf("categories" to data.toString()))
            messages[index] = current.copy(content = "$hint\n\n" + current.content.orEmpty())
            if (theseus.agent.llm.ContextBudget
                    .fits(LlmRequest(listOf(messages.first(), messages.last()), definitions), limit)
            ) {
                return
            }
        }
        messages[index] = current
    }

    companion object {
        private val DELETE_ALL_REMINDERS = ToolCall("direct", "delete_reminder", """{"scope":"all"}""")
        private val REMINDER_CHOICE = Regex("""(?iU)\s*(?:id\s*[:№#]?\s*|№\s*)?([0-9]+)[.!]?\s*""")
        private val SERIES_DELETE_ANSWER = Regex("""(?iU)\s*(?:удали\s+)?всю\s+серию[.!]?\s*""")
        private val SERIES_DELETE_TTL = Duration.ofHours(1)
        private const val SERIES_DELETE_EXPECTATION = "series_delete_expectation"
        private val PAYMENT = Regex("""(?iuU)\b(?:платил[аи]?|заплатил[аи]?|оплатил[аи]?|купил[аи]?)\b""")
        private val PRICE = Regex("""(?iuU)\b\d+\s+за\s+\p{L}""")
        private val REPLY_PURCHASE = Regex("""(?iuU)^\s*(?:ещ[её]\s+)?я\s*(?:\([\p{L} -]+\)\s*)?[-–—:]?\s*\d+(?:[.,]\d{1,2})?\s+\p{L}""")
        private val NEW_ACCOUNT = Regex("""(?iuU)\s*(создай|заведи|открой)\s+(новый\s+)?сч[её]т[.!]?\s*""")
        private val CHANGE_REQUEST = Regex("(?iu)^\\s*(перенеси|отложи|измени|передвинь|напомни ещё раз|лучше)")
        private val LINKED_CLARIFICATIONS = setOf("missing_time", "invalid_time", "invalid_date", "time_in_past")
        private val TOPIC_CLARIFICATIONS = setOf("clarify", "clarify_expense", "clarify_topic")
        private val REMINDER_TOPICS =
            LINKED_CLARIFICATIONS + setOf("missing_text", "choose_reminder", "show_reminder", "unsupported_recurrence")
        private val EXPENSE_UNRESTRICTED = setOf("accounts", "archive_list", "view", "journal", "create")

        const val DEFAULT_MAX_TOOL_ROUNDS = 2
        private const val PERSONA_HISTORY_MESSAGES = 5
        private const val DEFAULT_MODEL_CONTEXT = 18000
        private const val MAX_INPUT_TOKENS = 16000
        private const val OUTPUT_TOKENS = 2000
    }
}
