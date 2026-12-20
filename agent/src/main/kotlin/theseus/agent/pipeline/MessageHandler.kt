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
import org.slf4j.LoggerFactory
import theseus.agent.core.CoreClient
import theseus.agent.core.CoreUser
import theseus.agent.core.ToolResult
import theseus.agent.dialog.ListReference
import theseus.agent.llm.ChatMessage
import theseus.agent.llm.LlmClient
import theseus.agent.llm.LlmRequest
import theseus.agent.llm.Role
import theseus.agent.llm.ToolCall
import theseus.agent.llm.ToolDefinition
import theseus.agent.prompt.PromptBuilder
import theseus.agent.system.BotReply
import theseus.agent.system.NoUsageRecorder
import theseus.agent.system.ReplyPart
import theseus.agent.system.UsageRecorder
import theseus.agent.system.combineReminderReplies
import theseus.agent.texts.Texts
import java.time.Clock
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
    private val expenses: theseus.agent.expense.ExpenseFlow? = null,
) {
    private val log = LoggerFactory.getLogger(MessageHandler::class.java)
    private val toolsLock = Mutex()
    private val dialogue = DialogReplies(texts)
    private val persona = PersonaAnswers(texts)
    private var tools: List<ToolDefinition>? = null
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
        val budget = TurnBudget()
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
            dialogue.commandReply(text)?.let(::BotReply) ?: converse(user, text, eventId, replyMessageId, budget, sourceTime)
        } catch (e: CancellationException) {
            throw e
        } catch (e: theseus.agent.system.UncertainMcpException) {
            throw e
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
        val reply =
            try {
                conversation(user, text, eventId, replyMessageId, session, budget, now, sourceTime ?: now)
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
        val messages = mutableListOf(ChatMessage(Role.SYSTEM, prompt.system(user, now)))
        if (session != null) dialogs?.append(session.id, user.id, eventId, Role.USER, text, now)
        val expenseLink = replyMessageId?.let { expenses?.link(user, it) }
        val previous = session?.entries?.lastOrNull()?.takeIf { it.role == Role.ASSISTANT && replyMessageId == null }
        expenses?.continueChoice(user, eventId, text, expenseLink, previous?.eventId)?.let { return it }
        expenses?.continueSplit(user, eventId, text, expenseLink, previous?.eventId)?.let { return it }
        val reference = if (expenseLink == null) replyMessageId?.let { replyTargets.context(user, it) } else null
        reference?.unavailable?.let { return BotReply(it) }
        directRequest(user, text, eventId, replyMessageId, reference, zone, now, budget)?.let { return it }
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
        val toolContext =
            ToolContext(
                reference,
                CreationGuard(text, session?.entries.orEmpty(), texts.get("reply.created")),
                expenseLink,
                sourceTime,
            )
        val expenseContext = expenseLink?.let { expenses?.context(it, texts) }
        messages += ChatMessage(Role.USER, listOfNotNull(reference?.context, expenseContext, text).joinToString("\n\n"))
        repeat(maxToolRounds + 1) {
            round(user, messages, zone, now, "$eventId:usage:$it", budget, session, text, toolContext)?.let { return it }
        }
        log.warn("Превышено число раундов инструментов, user_id={}", user.id)
        return BotReply(texts.get("reply.budget"))
    }

    private suspend fun directRequest(
        user: CoreUser,
        text: String,
        eventId: String,
        replyMessageId: Long?,
        reference: ReplyReference?,
        zone: ZoneId,
        now: Instant,
        budget: TurnBudget,
    ): BotReply? {
        val call =
            if (replyMessageId == null) {
                ReminderRequests.create(text)
            } else if (reference?.id != null && actions != null) {
                val scope = ReminderRequests.deleteScope(text) ?: return null
                if (reference.recurring && scope.isEmpty()) {
                    val question = texts.get("reply.delete_reply_scope")
                    reference.card?.let { (_, card) -> recordQuotedView(user, "$eventId:direct", question, card, reference) }
                    return BotReply(question)
                }
                ReminderRequests.delete(reference.id, reference.recurring)
            } else {
                null
            }
        if (call == null) return null
        budget.trace.selected(call, null)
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
        budget.trace.model(request.role)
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
        budget.trace.mark("context_tools")
        val reference = toolContext.reference
        val expenseTools =
            reference == null &&
                expenses != null &&
                (toolContext.expenseRouted || expenses.separateTools(question, toolContext.expenseLink))
        val definitions =
            if (expenseTools) {
                addCategoryContext(expenses, user, messages, toolContext)
                listOf(expenses.intentTool.definition(question), dialogue.definition)
            } else {
                tools().filterNot { reference?.hides(it.name) == true } +
                    listOfNotNull(expenses?.route?.takeIf { reference == null && expenses.allowRouter(question) })
            }
        fitHistory(messages, definitions)
        val response = complete(user, LlmRequest(messages.toList(), definitions), usageKey, budget)
        log.debug("LLM ответила моделью {}, usage={}", response.model, response.usage)
        val calls = response.message.toolCalls
        return when {
            !expenseTools &&
                reference == null &&
                expenses?.allowRouter(question) == true &&
                calls.singleOrNull()?.name == theseus.agent.expense.EXPENSE_ROUTE -> {
                toolContext.expenseRouted = true
                null
            }
            reference == null && expenses?.intentTool?.rejectsCreate(calls, question) == true && !toolContext.expenseCreateRetried -> {
                toolContext.expenseCreateRetried = true
                toolContext.expenseRouted = true
                addExpenseContext(messages, texts.get("context.expense_create_retry"))
                null
            }
            reference == null && expenses?.accepts(calls, toolContext.expenseLink) == true ->
                expenses.dispatch(user, usageKey, calls, toolContext.expenseLink, toolContext.sourceTime, question)
            calls.isEmpty() -> finishWithoutTools(user, budget)
            reference != null && calls.any { !reference.allows(it, question) } -> {
                calls.firstNotNullOf { call -> reference.rejection(call, question)?.let { call to it } }.let { (call, reason) ->
                    budget.trace.rejected(call, reason)
                }
                val key =
                    when {
                        reference.items.isNotEmpty() -> "reply.reply_list"
                        reference.id == null -> "reply.reply_missing"
                        else -> "reply.reply_conflict"
                    }
                BotReply(texts.get(key))
            }
            calls.singleOrNull()?.let(dialogue::approvedTopic) == "show_reminder" ->
                if (CHANGE_REQUEST.containsMatchIn(question)) {
                    BotReply(texts.get("reply.clarify"))
                } else {
                    showReplyView(user, usageKey, budget, toolContext, calls)
                }
            else -> toolRound(user, messages, zone, now, usageKey, budget, session, question, toolContext, response.message)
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
        val targetChanges = calls.filter { it.name in TARGET_CHANGES }
        val candidates = candidateResult(messages, rawResults)
        if (ToolResultContext.incompleteSelection(rawResults.values, calls)) return BotReply(texts.get("reply.search_truncated"))
        val results =
            if (targetChanges.size > 1) {
                listOf(calls.first() to ReminderExecution(null, BotReply(renderer.choices(candidates, zone, now))))
            } else {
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
            }
        val rendered =
            results.map { (call, execution) ->
                budget.trace.mark("render")
                render(call, execution, candidates, zone, now)
            }
        return finishToolRound(user, usageKey, messages, toolContext, results, rendered, question)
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
        val data =
            buildJsonObject {
                put("references", Json.encodeToJsonElement(ListSerializer(ListReference.serializer()), refs))
            }
        actions?.recordReplyView(user, key, text, data)
    }

    private suspend fun recordQuotedView(
        user: CoreUser,
        key: String,
        text: String,
        card: ToolResult,
        reference: ReplyReference?,
    ) {
        val occurrence = reference?.occurrence
        if (occurrence == null) {
            actions?.recordReplyView(user, key, text, card)
        } else {
            recordList(user, key, text, listOf(ListReference(requireNotNull(reference.id), occurrence)))
        }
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
        if (!isAbout(call)) return execute(user, ReminderRequests.normalizeRelativeDate(call, question), key)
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
        if (query.isBlank() || !question.contains(query, ignoreCase = true)) {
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
                    core.listTools().filterNot { it.name == "expense_overview" }.map {
                        ToolDefinition(
                            it.name,
                            it.description,
                            it.inputSchema,
                        )
                    } +
                        dialogue.definition + listOfNotNull(memory?.referenceTool)
                ).also { tools = it }
        }

    private class ToolContext(
        var reference: ReplyReference?,
        val creationGuard: CreationGuard,
        val expenseLink: theseus.agent.expense.ExpenseLink?,
        val sourceTime: Instant,
    ) {
        val rawResults = mutableMapOf<String, String>()
        var view: Pair<String, ToolResult>? = reference?.card
        var expenseRouted = false
        var expenseCreateRetried = false
        var expenseCategoriesLoaded = false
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
        flow: theseus.agent.expense.ExpenseFlow,
        user: CoreUser,
        messages: MutableList<ChatMessage>,
        context: ToolContext,
    ) {
        if (context.expenseCategoriesLoaded) return
        context.expenseCategoriesLoaded = true
        val categories = flow.categoryContext(user, context.expenseLink) ?: return
        addExpenseContext(messages, texts.get("context.expense_categories", mapOf("categories" to categories)))
    }

    companion object {
        private val CHANGE_REQUEST = Regex("(?iu)^\\s*(перенеси|отложи|измени|передвинь|напомни ещё раз|лучше)")
        private val LINKED_CLARIFICATIONS = setOf("missing_time", "invalid_time", "invalid_date", "time_in_past")

        const val DEFAULT_MAX_TOOL_ROUNDS = 2
        private const val PERSONA_HISTORY_MESSAGES = 5
        private const val DEFAULT_MODEL_CONTEXT = 18000
        private const val MAX_INPUT_TOKENS = 16000
        private const val OUTPUT_TOKENS = 2000
    }
}
