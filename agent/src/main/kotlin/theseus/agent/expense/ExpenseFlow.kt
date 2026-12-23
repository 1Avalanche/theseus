package theseus.agent.expense

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import theseus.agent.core.CoreUser
import theseus.agent.llm.ToolCall
import theseus.agent.system.AgentStore
import theseus.agent.system.BotReply
import theseus.agent.system.Button
import theseus.agent.system.Incoming
import theseus.agent.system.SystemCore
import theseus.agent.texts.Texts
import java.time.Clock
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Модель описывает намерение. Цель, просмотр и подтверждение проходят через код и internal REST. */
@Suppress("TooManyFunctions", "LargeClass") // Координация экранов и операций расходов.
class ExpenseFlow(
    private val core: SystemCore,
    private val store: AgentStore,
    private val clock: Clock,
    texts: Texts = Texts.load("expense/texts.properties"),
) {
    private val render = ExpenseRender(texts, clock)
    private val cards = ExpenseCards(store, render)
    private val confirmations = ExpenseConfirmations(cards, render, clock, ::read)
    private val reports = ExpenseReports(cards, render)
    internal val intentTool = ExpenseIntentTool()

    internal fun isTopic(text: String): Boolean = expenseWords.containsMatchIn(text)

    internal fun requestsChange(text: String): Boolean = expenseChange.containsMatchIn(text)

    internal fun editsRecentEntry(
        call: ToolCall,
        text: String,
        recent: ExpenseLink?,
    ): Boolean =
        recent?.account != null &&
            recent.entries.isNotEmpty() &&
            call.expenseIntent()?.action in editActions &&
            entryEdit.containsMatchIn(text)

    internal suspend fun corrections(
        user: CoreUser,
        calls: List<ToolCall>,
        link: ExpenseLink?,
        text: String,
    ): List<ToolCall> =
        try {
            currentCorrection(calls, link, text) { account, entry ->
                read(
                    user,
                    buildJsonObject {
                        put("action", "purchase_entry")
                        put("account", account)
                        put("entry", entry)
                    },
                )
            }
        } catch (_: ExpenseClarification) {
            calls
        }

    internal fun context(
        link: ExpenseLink,
        texts: Texts,
        quoted: Boolean,
    ): String = link.context(texts, quoted)

    internal suspend fun dispatch(
        user: CoreUser,
        key: String,
        calls: List<ToolCall>,
        link: ExpenseLink?,
        now: Instant,
        text: String,
        recent: ExpenseLink?,
    ): BotReply {
        val call = calls.singleOrNull()?.takeIf { it.name == EXPENSE_TOOL }
        return when {
            call == null -> BotReply(render.text("details"))
            intentTool.rejectsCreate(calls, text, (link ?: recent).awaitsName(clock.instant())) -> BotReply(render.text("create_clarify"))
            else -> guarded { intent(user, key, call.normalizedExpense(text, user.name, link ?: recent), link, now, recent = recent) }
        }
    }

    suspend fun menu(
        user: CoreUser,
        event: String,
    ): BotReply = guarded { accountList(user, event, request("accounts"), render.text("title")) }

    internal suspend fun link(
        user: CoreUser,
        message: Long,
    ): ExpenseLink? = cards.link(user, message)

    internal suspend fun directRequest(
        user: CoreUser,
        event: String,
        command: ExpenseRequest,
        link: ExpenseLink?,
        recent: ExpenseLink?,
        isReply: Boolean,
        now: Instant,
    ): BotReply =
        guarded {
            when (command) {
                is ExpenseRequest.ListAccounts -> {
                    val action = if (command.archive) "archive_list" else "accounts"
                    accountList(user, event, request(action), render.text("title"))
                }
                is ExpenseRequest.DeleteGroup -> deleteGroup(user, event, command, command.resolve(link, recent, isReply), now)
                is ExpenseRequest.DeleteAccount -> {
                    val intent = ExpenseIntent("delete_account", account = command.name, accountStatus = command.status)
                    val target = link ?: recent?.takeIf { command.quoted }
                    when {
                        command.quoted && target?.account == null -> BotReply(render.text("delete_target"))
                        isReply && link == null && command.name == null -> BotReply(render.text("delete_target"))
                        else -> selectAccount(user, event, intent, target, now, requireSelection = isReply && link == null)
                    }
                }
            }
        }

    private suspend fun deleteGroup(
        user: CoreUser,
        event: String,
        command: ExpenseRequest.DeleteGroup,
        scope: String?,
        now: Instant,
    ): BotReply =
        when {
            scope != null -> confirmations.preview(user, event, request("delete_accounts").with("scope", scope))
            command.scope != null -> result("delete_scope_conflict")
            else ->
                cards.linked(
                    BotReply(render.text("delete_scope")),
                    ExpenseLink(view = "choice", source = now.toString(), expected = DELETE_SCOPE_EXPECTATION),
                )
        }

    internal suspend fun recent(
        user: CoreUser,
        event: String,
    ): ExpenseLink? = store.expenseContext(user, event)

    internal fun rememberClarification(
        reply: BotReply,
        link: ExpenseLink?,
    ): BotReply {
        val pending =
            link?.takeIf {
                it.view == "draft" && (it.draft != null || it.participantAddition != null) && it.isFresh(clock.instant())
            }
        return cards.linked(reply, pending ?: ExpenseLink(view = "choice", expected = "expense_target"))
    }

    /** Цель берём из доставленной карточки или из строки доставленного списка. */
    internal suspend fun correctAmount(
        user: CoreUser,
        event: String,
        text: String,
        link: ExpenseLink?,
    ): BotReply? {
        val change = ExpenseAmountChange.parse(text) ?: return null
        val account = link?.account ?: return if (change.number != null) result("entry") else null
        val entry = change.target(link) ?: return result("entry")
        return guarded {
            val state = snapshot(user, account)
            val row =
                read(
                    user,
                    buildJsonObject {
                        put("action", "${entry.kind}_entry")
                        put("account", account)
                        put("entry", entry.id)
                    },
                )
            if (row.boolean("voided")) clarify("stale")
            val previous = row.number("total") ?: row.requiredNumber("kopecks")
            if (change.previous != null && previous != expenseKopecks(change.previous, null)) clarify("amount_changed")
            val amount = change.amount
            val drafts = ExpenseDrafts(state, clock.instant())
            val body =
                buildJsonObject {
                    put("action", "edit_${entry.kind}")
                    put("account", account)
                    put("version", state.obj("account").requiredNumber("version"))
                    put("entry", entry.id)
                    if (entry.kind == "purchase") {
                        val updated = drafts.purchase(PurchaseIntent(amount = amount, perParticipant = false), row)
                        put("purchases", JsonArray(listOf(updated)))
                    } else {
                        put("repayment", drafts.repayment(RepaymentIntent(amount = amount), row))
                    }
                }
            confirmations.preview(user, event, body, entryNumber = change.number)
        }
    }

    internal suspend fun continueAmount(
        user: CoreUser,
        event: String,
        text: String,
        link: ExpenseLink?,
    ): BotReply? {
        val expected = link?.expected ?: return null
        if (expected !in setOf("purchase_amount", "repayment_how_much")) return null
        val draft = link.draft ?: return null
        val answer = amountAnswer.matchEntire(text)
        if (answer == null && !negativeAmountAnswer.matches(text)) return null
        if (!link.isFresh(clock.instant())) return result("stale")
        if (answer == null) return cards.linked(BotReply(render.text("amount")), link)
        val amount = answer.groupValues[1]
        val updated =
            if (expected == "purchase_amount") {
                draft.withNextAmount(amount)
            } else {
                draft.copy(repayment = requireNotNull(draft.repayment).copy(amount = amount))
            }
        return intent(user, event, Json.encodeToString(updated), link, Instant.parse(link.source))
    }

    internal suspend fun continueDraft(
        user: CoreUser,
        event: String,
        text: String,
        link: ExpenseLink?,
    ): BotReply? {
        val pending = link?.takeIf { it.view == "draft" } ?: return null
        val addition = pending.participantAddition
        return if (addition != null) {
            continueParticipantPolicy(user, event, text, pending, addition)
        } else {
            continueIntentDraft(user, event, text, pending)
        }
    }

    private suspend fun continueIntentDraft(
        user: CoreUser,
        event: String,
        text: String,
        link: ExpenseLink,
    ): BotReply? {
        val draft = link.draft
        val answer = text.trim().trimEnd('.', '!')
        if (draft == null || answer.isBlank() || !link.isFresh(clock.instant())) return null
        val normalized = answer.normalizedExpenseName()
        val source = Instant.parse(link.source)
        return when {
            normalized in cancelDraftAnswers -> result("cancelled")
            link.expected == "add_payer" && normalized in setOf("да", "добавь", "да, добавь") -> {
                val updated = draft.copy(names = draft.names + requireNotNull(link.pendingPayer))
                intent(user, event, Json.encodeToString(updated), link, source)
            }
            link.expected == "account_name" && simpleName.matches(answer) ->
                intent(user, event, Json.encodeToString(draft.copy(name = answer)), link, source)
            link.expected == "purchase_description" -> resolveDescription(user, event, draft, link, source, answer)
            link.expected == "purchase_payer" -> resolvePayer(user, event, draft, link, source, answer)
            link.expected == "owner" -> resolveOwner(user, event, draft, link, source, answer)
            else -> null
        }
    }

    private suspend fun resolveDescription(
        user: CoreUser,
        event: String,
        draft: ExpenseIntent,
        link: ExpenseLink,
        source: Instant,
        answer: String,
    ): BotReply? {
        if (draft.action != "purchase" || link.account == null || requestsChange(answer)) return null
        val description = descriptionAnswer.matchEntire(answer)?.groupValues?.get(1) ?: return null
        val index = draft.purchases.indexOfFirst { it.description.isNullOrBlank() }
        if (index < 0) return null
        val purchases = draft.purchases.mapIndexed { i, item -> if (i == index) item.copy(description = description) else item }
        return intent(user, event, Json.encodeToString(draft.copy(purchases = purchases)), link, source)
    }

    private suspend fun continueParticipantPolicy(
        user: CoreUser,
        event: String,
        text: String,
        link: ExpenseLink,
        addition: PendingParticipantAddition,
    ): BotReply? {
        if (text.normalizedExpenseName().trimEnd('.', '!') in cancelDraftAnswers) return result("cancelled")
        val policy = ExpenseHistoryPolicy.parse(text) ?: return null
        if (!link.isFresh(clock.instant())) return result("stale")
        return guarded { confirmations.participantAddition(user, event, addition, policy) }
    }

    private suspend fun resolvePayer(
        user: CoreUser,
        event: String,
        draft: ExpenseIntent,
        link: ExpenseLink,
        source: Instant,
        answer: String,
    ): BotReply? {
        val account = link.account ?: return null
        val index = draft.purchases.indexOfFirst { it.payer.isNullOrBlank() }
        if (draft.action != "purchase" || index < 0) return null
        return guarded {
            val people = ExpensePeople(snapshot(user, account))
            val id = runCatching { people.id(answer) }.getOrNull()?.takeIf { it in people.active() } ?: return null
            val purchases = draft.purchases.mapIndexed { i, item -> if (i == index) item.copy(payer = people.label(id)) else item }
            intent(user, event, Json.encodeToString(draft.copy(purchases = purchases)), link, source)
        }
    }

    private suspend fun resolveOwner(
        user: CoreUser,
        event: String,
        draft: ExpenseIntent,
        link: ExpenseLink,
        source: Instant,
        answer: String,
    ): BotReply? {
        val account = link.account ?: return null
        if (draft.action !in setOf("purchase", "repayment")) return null
        return guarded {
            val state = snapshot(user, account)
            val people = ExpensePeople(state)
            val id =
                try {
                    people.id(answer)
                } catch (_: ExpenseClarification) {
                    return null
                }
            if (id !in people.active() || (people.ownerId() != null && people.ownerId() != id)) return@guarded result("stale")
            val resolved = draft.withPayerIdentity(people.label(id))
            intent(user, event, Json.encodeToString(resolved), link, source)
        }
    }

    internal fun askName(now: Instant): BotReply =
        cards.linked(
            BotReply(render.text("account_name")),
            ExpenseLink(draft = ExpenseIntent("create"), view = "draft", expected = "account_name", source = now.toString()),
        )

    internal suspend fun continueDeleteScope(
        user: CoreUser,
        event: String,
        text: String,
        link: ExpenseLink?,
    ): BotReply? {
        if (link?.expected != DELETE_SCOPE_EXPECTATION) return null
        val command = ExpenseRequests.scopeAnswer(text) ?: return null
        val now = clock.instant()
        return if (link.source
                ?.let(Instant::parse)
                ?.plus(Duration.ofHours(1))
                ?.isAfter(now) == true
        ) {
            directRequest(user, event, command, null, null, isReply = false, now)
        } else {
            result("stale")
        }
    }

    internal suspend fun continueSplit(
        user: CoreUser,
        event: String,
        text: String,
        linked: ExpenseLink?,
    ): BotReply? {
        if (text.trim().trimEnd('.', '!').normalizedExpenseName() != "на всех") return null
        val link = linked?.takeIf { it.draft != null } ?: return null
        val draft = link.draft?.takeIf { it.action == "purchase" && it.purchases.isNotEmpty() } ?: return null
        val source = link.source?.let(Instant::parse) ?: return null
        if (source.plus(Duration.ofHours(1)) <= clock.instant()) return BotReply(render.text("stale"))
        val updated = draft.copy(purchases = draft.purchases.map { if (it.people == null) it.copy(all = true, count = null) else it })
        return intent(user, event, Json.encodeToString(updated), link, source)
    }

    internal suspend fun continueChoice(
        user: CoreUser,
        event: String,
        text: String,
        linked: ExpenseLink?,
    ): BotReply? {
        val sourceLink = linked?.takeIf { it.draft != null } ?: return null
        val draft = sourceLink.draft ?: return null
        val selected = sourceLink.choices.resolve(text) ?: return null
        val source = sourceLink.source?.let(Instant::parse) ?: return null
        if (source.plus(Duration.ofHours(1)) <= clock.instant()) return BotReply(render.text("stale"))
        return guarded { runIntent(user, event, draft.forChoice(selected), ExpenseLink(selected.id, sourceLink.entries), source) }
    }

    internal suspend fun categoryContext(
        user: CoreUser,
        link: ExpenseLink?,
    ): JsonArray? {
        val account = link?.account
        val body = if (account == null) request("dialog_context") else request("snapshot", account)
        val response =
            try {
                core.request("POST", path(user), body, null)
            } catch (_: java.io.IOException) {
                return null
            }
        if (response.status == HttpStatusCode.Forbidden.value) throw ExpenseAccessRevoked()
        val data = response.body
        return when {
            !response.successful -> null
            account == null -> JsonArray(data.rows("accounts").map { JsonObject(it - "categories") })
            else ->
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("name", data.obj("account").string("name"))
                            val people = ExpensePeople(data)
                            put("people", JsonArray(people.active().map { JsonPrimitive(people.label(it)) }))
                            put("owner", people.ownerId()?.let(people::label))
                        },
                    ),
                )
        }
    }

    suspend fun sent(
        userId: Long,
        chatId: Long,
        message: Long,
        key: String?,
        event: String? = null,
    ) = cards.sent(userId, chatId, message, key, event)

    internal suspend fun intent(
        user: CoreUser,
        key: String,
        raw: String,
        link: ExpenseLink?,
        now: Instant,
        allowDelete: Boolean = false,
        recent: ExpenseLink? = null,
    ): BotReply {
        val intent =
            runCatching { expenseJson.decodeFromString<ExpenseIntent>(raw) }.getOrNull()
                ?: return BotReply(render.text("details"))
        if (intent.action == "delete_accounts" || intent.action == "delete_account" && !allowDelete) {
            return result("delete_explicit")
        }
        val target =
            link ?: recent?.takeIf {
                if (intent.action in entryActions) {
                    it.entries.isNotEmpty()
                } else {
                    intent.account == null && it.view in setOf("summary", "journal", "receipt", "report", "person")
                }
            }
        val source = target?.source?.let(Instant::parse) ?: now
        if (target?.source != null && source.plus(Duration.ofHours(1)) <= clock.instant()) return result("stale")
        return try {
            runIntent(user, key, intent, target, source)
        } catch (issue: ExpenseClarification) {
            val draft =
                ExpenseLink(target?.account, target?.entries.orEmpty(), intent, source.toString(), view = "draft", expected = issue.textKey)
            cards.linked(BotReply(render.text(issue.textKey)), draft)
        } catch (_: DateTimeException) {
            BotReply(render.text("date"))
        }
    }

    suspend fun callback(
        input: Incoming,
        user: CoreUser,
    ): BotReply =
        guarded {
            val data = input.callback.orEmpty().split(':')
            if (data.firstOrNull() == "xm") return@guarded monthly(user, input.id, data)
            val token =
                data.getOrNull(2)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                    ?: throw ExpenseClarification("stale")
            val card = cards.card(user, token) ?: throw ExpenseClarification("stale")
            val mode = card.string("mode")
            val issued = Instant.parse(requireNotNull(card.string("at")))
            val body = card.obj("request")
            if (mode == "confirm") {
                val action = data.getOrNull(1)?.takeIf { it in setOf("y", "n") } ?: clarify("stale")
                return@guarded resolveConfirmation(user, input, token, issued, body, action)
            }
            showCard(user, input.id, mode, body, issued)
        }

    @Suppress("ReturnCount") // Повторы и обработанные карточки завершаются без новой записи.
    private suspend fun resolveConfirmation(
        user: CoreUser,
        input: Incoming,
        token: UUID,
        issued: Instant,
        body: JsonObject,
        action: String,
    ): BotReply {
        val state = cards.state(token, input.id)
        val message = input.callbackMessageId
        when (state) {
            ExpenseCardState.CANCELLED -> return result("cancelled", message)
            ExpenseCardState.PROCESSED -> return result("processed", message)
            ExpenseCardState.APPLYING, ExpenseCardState.REPLAY -> {
                if (action == "n") return result("processed", message)
            }
            ExpenseCardState.OPEN -> {
                if (issued.plus(Duration.ofHours(1)) <= clock.instant()) return result("stale", message)
                if (action == "n") {
                    cards.cancelOperation(user, token, input.id)
                    return result("cancelled", message)
                }
                cards.recordSource(user, token, input.id)
            }
        }
        return commit(user, input.id, token, issued, body).copy(clearKeyboardMessageId = message)
    }

    private fun result(
        key: String,
        message: Long? = null,
    ): BotReply = cards.linked(BotReply(render.text(key), clearKeyboardMessageId = message), ExpenseLink(view = "result"))

    private suspend fun showCard(
        user: CoreUser,
        event: String,
        mode: String?,
        body: JsonObject,
        issued: Instant,
    ): BotReply =
        when (mode) {
            "intent", "delete_intent" -> {
                if (issued.plus(Duration.ofHours(1)) <= clock.instant()) throw ExpenseClarification("stale")
                selectedIntent(user, event, body, issued)
            }
            "participant_policy" -> {
                if (issued.plus(Duration.ofHours(1)) <= clock.instant()) throw ExpenseClarification("stale")
                val addition =
                    Json.decodeFromJsonElement(PendingParticipantAddition.serializer(), body.obj("addition"))
                val policy =
                    if (body.boolean("include_previous_expenses")) ExpenseHistoryPolicy.FROM_START else ExpenseHistoryPolicy.FUTURE
                confirmations.participantAddition(user, event, addition, policy)
            }
            "preview" -> confirmations.preview(user, event, body)
            "view" -> summary(user, event, snapshot(user, body.requiredNumber("account")), body.string("view") ?: "brief")
            "person" -> reports.report(read(user, request("report", body.requiredNumber("account"))), body.requiredNumber("person"))
            "report_page" -> reportPage(user, event, body)
            "journal" -> journal(user, event, body)
            "accounts" -> accountList(user, event, body, render.text("title"))
            else -> clarify("stale")
        }

    private suspend fun runIntent(
        user: CoreUser,
        key: String,
        intent: ExpenseIntent,
        link: ExpenseLink?,
        source: Instant,
    ): BotReply =
        when (intent.action) {
            "accounts", "archive_list" -> accountList(user, key, request(intent.action), render.text("title"))
            "create" -> create(user, key, intent, link, source)
            else -> selectAccount(user, key, intent, link, source)
        }

    @Suppress("ReturnCount") // Отдельные выходы для пустого списка, выбора и подтверждения.
    private suspend fun selectAccount(
        user: CoreUser,
        key: String,
        intent: ExpenseIntent,
        link: ExpenseLink?,
        source: Instant,
        requireSelection: Boolean = false,
    ): BotReply {
        val candidates = accountCandidates(user, intent, link)
        if (candidates.isEmpty()) {
            if (intent.action == "delete_account") {
                return result(if (intent.accountStatus == null) "delete_target" else "delete_status_missing")
            }
            val reply = if (intent.account == null) render.text("empty") else render.text("account")
            return cards.linked(BotReply(reply), ExpenseLink(draft = intent, source = source.toString()))
        }
        val unnamed = intent.action == "delete_account" && link?.account == null && intent.account.isNullOrBlank()
        if (candidates.size > 1 || requireSelection || unnamed) return confirmations.choose(user, key, intent, link, source, candidates)
        val selected = candidates.single().requiredNumber("id")
        return try {
            val state = selectedSnapshot(user, selected, intent, link)
            onAccount(user, key, intent, state, link, source)
        } catch (issue: ExpenseClarification) {
            if (intent.action == "delete_account") return result(issue.textKey)
            cards.linked(
                BotReply(render.text(issue.textKey)),
                ExpenseLink(selected, link?.entries.orEmpty(), intent, source.toString(), view = "draft", expected = issue.textKey),
            )
        }
    }

    private suspend fun selectedSnapshot(
        user: CoreUser,
        account: Long,
        intent: ExpenseIntent,
        link: ExpenseLink?,
    ): JsonObject {
        if (intent.action != "delete_account") return snapshot(user, account)
        val state = if (link?.isDeletionList() == true) deletionSnapshot(user, account) else snapshot(user, account)
        validateDeletion(state.obj("account"), intent, link)
        return state
    }

    private suspend fun accountCandidates(
        user: CoreUser,
        intent: ExpenseIntent,
        link: ExpenseLink?,
    ): List<JsonObject> {
        val named = intent.account?.normalizedExpenseName()
        if (intent.action == "delete_account") return deletionCandidates(user, intent, link)
        if (link?.account != null) {
            val card = snapshot(user, link.account).obj("account")
            if (named != null && named != card.string("name")?.normalizedExpenseName()) throw ExpenseClarification("account")
            return listOf(card)
        }
        val accounts = read(user, request("accounts")).rows("accounts")
        if (named == null) return accounts
        val active = accounts.filter { it.string("name")?.normalizedExpenseName() == named }
        return when {
            intent.action == "reopen" -> archiveMatches(user, named)
            intent.action in readAccountActions -> active + archiveMatches(user, named)
            active.isNotEmpty() -> active
            else -> archiveMatches(user, named)
        }
    }

    private suspend fun deletionCandidates(
        user: CoreUser,
        intent: ExpenseIntent,
        link: ExpenseLink?,
    ): List<JsonObject> {
        if (link?.account != null) {
            val account = snapshot(user, link.account).obj("account")
            validateDeletion(account, intent, link)
            return listOf(account)
        }
        if (link?.isDeletionList() == true) {
            return link.choices.filter { it.matchesDeletion(intent) }.map { choice ->
                val account = deletionSnapshot(user, choice.id).obj("account")
                validateDeletion(account, intent, link)
                account
            }
        }
        val name = intent.account?.normalizedExpenseName()
        val active =
            if (intent.accountStatus == ExpenseAccountStatus.ARCHIVED) {
                emptyList()
            } else {
                read(user, request("accounts")).rows("accounts").filter { it.accountChoice().matchesDeletion(intent) }
            }
        val archived = if (intent.accountStatus == ExpenseAccountStatus.ACTIVE) emptyList() else archiveMatches(user, name)
        return (active + archived).take(MAX_CHOICES)
    }

    private suspend fun deletionSnapshot(
        user: CoreUser,
        account: Long,
    ): JsonObject =
        try {
            snapshot(user, account)
        } catch (issue: ExpenseClarification) {
            if (issue.textKey == "account") clarify("delete_list_stale")
            throw issue
        }

    private suspend fun selectedIntent(
        user: CoreUser,
        key: String,
        body: JsonObject,
        source: Instant,
    ): BotReply {
        val intent = Json.decodeFromJsonElement(ExpenseIntent.serializer(), body.obj("intent"))
        val link = ExpenseLink(body.requiredNumber("account"))
        return runIntent(user, key, if (intent.action == "delete_account") intent else intent.copy(account = null), link, source)
    }

    private suspend fun create(
        user: CoreUser,
        key: String,
        intent: ExpenseIntent,
        link: ExpenseLink?,
        source: Instant,
    ): BotReply {
        val active = read(user, request("accounts"))
        if (active.rows("accounts").size >= MAX_ACTIVE_ACCOUNTS) {
            return accountList(user, key, request("accounts"), render.text("account_limit"))
        }
        val name = (intent.name ?: intent.account)?.takeIf { it.isNotBlank() } ?: clarify("account_name")
        val participants = ExpenseParticipants(intent, user.name)
        val body =
            buildJsonObject {
                put("action", "create")
                put("name", name)
                participants.writeTo(this)
                link?.draft?.takeIf { it.action != "create" && intent.purchases.isEmpty() }?.let {
                    put("_draft", Json.encodeToJsonElement(ExpenseIntent.serializer(), it))
                    put("_source", source.toString())
                }
            }
        val prompt =
            if (participants.names.isEmpty()) {
                render.text("create_empty", "name" to name)
            } else {
                render.text("create", "name" to name, "people" to participants.display())
            }
        val duplicate = active.rows("accounts").any { it.string("name")?.normalizedExpenseName() == name.normalizedExpenseName() }
        val heading = if (duplicate) render.text("create_another", "prompt" to prompt) else prompt
        if (intent.purchases.isEmpty()) return confirmations.confirm(user, key, body, listOf(escapeExpenseHtml(heading)))
        val state = buildJsonObject { put("account", buildJsonObject { put("timezone", user.timezone) }) }
        return confirmations.initial(user, key, body, heading, InitialPurchases(intent, participants, state, source))
    }

    @Suppress("ReturnCount") // Отчёты и неполные покупки завершают ход до предпросмотра.
    private suspend fun onAccount(
        user: CoreUser,
        key: String,
        intent: ExpenseIntent,
        snapshot: JsonObject,
        link: ExpenseLink?,
        source: Instant,
    ): BotReply {
        val account = snapshot.obj("account")
        if (intent.action == "view") return summary(user, key, snapshot, intent.view ?: "brief")
        if (intent.action == "journal") return journal(user, key, journalRequest(intent, snapshot, source))
        if (account.string("archived_at") != null && intent.action in setOf("purchase", "repayment")) {
            return archivedDraft(user, key, intent, account, source)
        }
        if (intent.action == "add_person") {
            return addParticipants(user, key, intent, snapshot, source)
        }
        confirmations.missingAmount(intent, account.requiredNumber("id"), source)?.let { return it }
        confirmations.missingPayer(intent, account.requiredNumber("id"), source)?.let { return it }
        val body = mutation(user, intent, snapshot, link, source)
        if (intent.action in peopleActions) {
            val label = intent.name ?: intent.person ?: throw ExpenseClarification("person")
            return confirmations.confirm(user, key, body, listOf(render.html("person_change", "name" to label)))
        }
        return confirmations.preview(
            user,
            key,
            JsonObject(body + ("version" to JsonPrimitive(account.requiredNumber("version")))),
            entryNumber = intent.number,
        )
    }

    private suspend fun addParticipants(
        user: CoreUser,
        key: String,
        intent: ExpenseIntent,
        snapshot: JsonObject,
        source: Instant,
    ): BotReply {
        val account = snapshot.obj("account")
        val participants = ExpenseParticipants(intent, user.name)
        if (participants.owner != null && ExpensePeople(snapshot).ownerId() != null) return result("owner_exists")
        val body =
            buildJsonObject {
                put("action", "add_person")
                put("account", account.requiredNumber("id"))
                put("version", account.requiredNumber("version"))
                participants.writeTo(this)
            }
        val prompt = render.text("add_people", "name" to account.string("name").orEmpty(), "people" to participants.display())
        val request =
            if (intent.purchases.isEmpty()) {
                body
            } else {
                val batch = InitialPurchases(intent, participants, snapshot, source)
                confirmations.initialClarification(batch, account.requiredNumber("id"))?.let { return it }
                confirmations.withInitialPurchases(body, batch)
            }
        if (snapshot.rows("balances").any { it.requiredNumber("balance") != 0L }) {
            return confirmations.askParticipantPolicy(user, key, PendingParticipantAddition(request, prompt))
        }
        return if (intent.purchases.isEmpty()) {
            confirmations.confirm(user, key, request, listOf(escapeExpenseHtml(prompt)))
        } else {
            confirmations.preview(user, key, request, prompt)
        }
    }

    private suspend fun archivedDraft(
        user: CoreUser,
        key: String,
        intent: ExpenseIntent,
        account: JsonObject,
        source: Instant,
    ): BotReply {
        val body =
            JsonObject(
                request("reopen", account.requiredNumber("id"), account.requiredNumber("version")) +
                    mapOf(
                        "_draft" to Json.encodeToJsonElement(ExpenseIntent.serializer(), intent),
                        "_source" to JsonPrimitive(source.toString()),
                    ),
            )
        return confirmations.confirm(user, key, body, listOf(render.html("archived_draft", "name" to account.string("name").orEmpty())))
    }

    @Suppress("CyclomaticComplexMethod") // Независимые поля подтверждаемой команды.
    private suspend fun mutation(
        user: CoreUser,
        intent: ExpenseIntent,
        snapshot: JsonObject,
        link: ExpenseLink?,
        source: Instant,
    ): JsonObject {
        val account = snapshot.obj("account")
        val drafts = ExpenseDrafts(snapshot, source)
        val entry = if (intent.action in entryActions) entryTarget(intent, link) else null
        val old =
            if (intent.action.startsWith("edit_")) {
                read(
                    user,
                    buildJsonObject {
                        put("action", "${requireNotNull(entry).kind}_entry")
                        put("account", account.requiredNumber("id"))
                        put("entry", entry.id)
                    },
                )
            } else {
                null
            }
        return buildJsonObject {
            put("action", intent.action)
            put("account", account.requiredNumber("id"))
            put("version", account.requiredNumber("version"))
            if (entry != null) put("entry", entry.id)
            if (intent.name != null) put("name", intent.name)
            when (intent.action) {
                "purchase", "edit_purchase" -> {
                    if (intent.purchases.isEmpty()) clarify(if (old == null) "purchase_details" else "edit_changes")
                    if (old != null && intent.purchases == listOf(PurchaseIntent())) clarify("edit_changes")
                    put("purchases", JsonArray(intent.purchases.map { drafts.purchase(it, old) }))
                }
                "repayment", "edit_repayment" ->
                    put(
                        "repayment",
                        drafts.repayment(
                            intent.repayment?.takeUnless { old != null && it == RepaymentIntent() }
                                ?: if (old == null) RepaymentIntent() else clarify("edit_changes"),
                            old,
                        ),
                    )
                "rename_person", "leave_person", "return_person", "owner_person" ->
                    put(
                        "entry",
                        ExpensePeople(snapshot).id(
                            intent.person ?: clarify("person"),
                        ),
                    )
                "archive", "reopen", "delete_account", "void_purchase", "void_repayment", "add_person" -> Unit
                else -> clarify("details")
            }
        }
    }

    @Suppress("ReturnCount") // Устаревший снимок обрабатывается до чтения квитанции.
    private suspend fun commit(
        user: CoreUser,
        event: String,
        token: UUID,
        issued: Instant,
        body: JsonObject,
    ): BotReply {
        val wire = JsonObject(body.filterKeys { !it.startsWith('_') }).with("confirmed_at", issued.toString())
        val (result, cached) = cards.submit(user, "expense:$token:apply", wire, core)
        val account = body.number("account")
        val error = result.body.obj("error").string("code")
        if (body.string("action") == "delete_accounts" && error in setOf("confirmation_stale", "confirmation_required")) {
            return result("group_stale")
        }
        if (account != null && error in setOf("confirmation_stale", "invalid_state")) {
            return summary(user, event, snapshot(user, account), "brief", prefix = render.text("stale"))
        }
        val reply = checked(result)
        val draft = body["_draft"] as? JsonObject
        val targetId = reply.obj("account").number("id")
        if (cached && targetId != null) snapshot(user, targetId)
        return when {
            reply.boolean("deleted") -> result("delete_deleted")
            reply.number("deleted_count") != null -> result("group_deleted")
            draft != null -> {
                val intent = Json.decodeFromJsonElement(ExpenseIntent.serializer(), draft)
                runIntent(
                    user,
                    "$event:resumed",
                    intent.copy(account = null),
                    ExpenseLink(requireNotNull(targetId)),
                    Instant.parse(requireNotNull(body.string("_source"))),
                )
            }
            wire.string("action") in receiptActions -> {
                cards.formatted(
                    listOf(render.html("receipt")),
                    emptyList(),
                    ExpenseLink(targetId, wire.appliedEntries(reply), view = "receipt"),
                )
            }
            else -> summary(user, event, reply, "brief", prefix = render.text(accountResultText[wire.string("action")] ?: "saved"))
        }
    }

    private suspend fun monthly(
        user: CoreUser,
        key: String,
        data: List<String>,
    ): BotReply {
        val account = data.getOrNull(2)?.toLongOrNull() ?: throw ExpenseClarification("stale")
        val option = data.getOrNull(1)?.takeIf { it == "a" || it == "k" } ?: clarify("stale")
        if (option == "k" && cards.submittedMonthly(key)) return keepMonthly(user, key, account)
        if (!read(user, request("monthly_status", account)).boolean("pending")) return result("monthly_done")
        if (option == "a") {
            val snapshot = snapshot(user, account)
            val body = request("archive", account, snapshot.obj("account").requiredNumber("version"))
            return confirmations.preview(user, key, body)
        }
        return keepMonthly(user, key, account)
    }

    private suspend fun keepMonthly(
        user: CoreUser,
        key: String,
        account: Long,
    ): BotReply {
        val saved = checked(cards.submit(user, "$key:monthly", request("monthly_keep", account), core).first)
        return result(if (saved.boolean("kept")) "monthly_kept" else "monthly_done")
    }

    private suspend fun accountList(
        user: CoreUser,
        key: String,
        body: JsonObject,
        title: String,
    ): BotReply {
        val result = read(user, body)
        val accounts = result.rows("accounts")
        val rows =
            accounts
                .mapIndexed { index, account ->
                    listOf(
                        cards.button(
                            user,
                            "$key:account:$index",
                            render.accountLabel(account),
                            "view",
                            request("snapshot", account.requiredNumber("id")),
                            clock.instant(),
                        ),
                    )
                }.toMutableList()
        val cursor = result.string("cursor")
        if (cursor != null) rows += listOf(button(user, "$key:next", "next", "accounts", body.with("cursor", cursor)))
        if (body.string("action") ==
            "accounts"
        ) {
            rows += listOf(button(user, "$key:archive", "archive_list", "accounts", request("archive_list")))
        } else if (accounts.isNotEmpty()) {
            rows += listOf(button(user, "$key:clear", "archive_clear", "preview", request("delete_accounts").with("scope", "archive")))
        }
        val view = requireNotNull(body.string("action"))
        val content = if (accounts.isEmpty()) render.text(if (view == "accounts") "empty" else "archive_empty") else title
        val visible =
            accounts.map {
                AccountChoice(it.requiredNumber("id"), it.string("name").orEmpty(), view == "accounts")
            }
        val heading = if (accounts.isEmpty()) escapeExpenseHtml(content) else "<b>" + escapeExpenseHtml(content) + "</b>"
        return cards.formatted(listOf(heading), rows, ExpenseLink(choices = visible, view = view))
    }

    private suspend fun archiveMatches(
        user: CoreUser,
        name: String?,
    ): List<JsonObject> {
        val matches = mutableListOf<JsonObject>()
        var cursor: String? = null
        do {
            val page = read(user, request("archive_list").with("cursor", cursor))
            matches += page.rows("accounts").filter { name == null || it.string("name")?.normalizedExpenseName() == name }
            cursor = page.string("cursor")
        } while (cursor != null && matches.size < MAX_CHOICES)
        return matches.take(MAX_CHOICES)
    }

    @Suppress("ReturnCount") // Отчёты и список участников не получают кнопки сводки.
    private suspend fun summary(
        user: CoreUser,
        key: String,
        snapshot: JsonObject,
        view: String,
        prefix: String? = null,
    ): BotReply {
        val account = snapshot.obj("account")
        val id = account.requiredNumber("id")
        when (view) {
            "person", "date" -> return reportPage(user, key, request("report", id).with("view", view))
            "final" -> return cards.formatted(render.summary(snapshot, view), emptyList(), ExpenseLink(id, view = "summary"))
        }
        val views =
            listOf("person", "date", "final").map {
                button(user, "$key:view:$it", it, "view", request("snapshot", id).with("view", it))
            }
        val action = if (account.string("archived_at") == null) "archive" else "reopen"
        val journal = button(user, "$key:journal", "journal", "journal", request("journal", id))
        val status = button(user, "$key:$action", action, "preview", request(action, id, account.requiredNumber("version")))
        val delete =
            button(user, "$key:delete", "delete_account", "preview", request("delete_account", id, account.requiredNumber("version")))
        val content = listOfNotNull(prefix?.let(::escapeExpenseHtml)) + render.summary(snapshot, view)
        val rows = (views + listOf(journal, status, delete)).map(::listOf)
        return cards.formatted(content, rows, ExpenseLink(id, view = "summary"))
    }

    private suspend fun reportPage(
        user: CoreUser,
        key: String,
        body: JsonObject,
    ): BotReply {
        val id = body.requiredNumber("account")
        val snapshot = read(user, request("report", id))
        val version = snapshot.obj("account").requiredNumber("version")
        if (body.number("version")?.let { it != version } == true) {
            return summary(user, key, snapshot, "brief", prefix = render.text("stale"))
        }
        val participants = body.string("view") == "person"
        val report = if (participants) reports.participants(snapshot) else reports.report(snapshot)
        val index = body.number("page")?.toInt() ?: 0
        val part = report.parts.getOrNull(index) ?: clarify("stale")
        val navigation =
            listOfNotNull(
                (index - 1 to "previous").takeIf { index > 0 },
                (index + 1 to "next").takeIf { index < report.parts.lastIndex },
            ).map { (page, label) ->
                val next = JsonObject(body + mapOf("page" to JsonPrimitive(page), "version" to JsonPrimitive(version)))
                button(user, "$key:$label", label, "report_page", next)
            }
        val back = if (participants) listOf(button(user, "$key:back", "back_account", "view", request("snapshot", id))) else emptyList()
        val rows = listOf(navigation, back).filter { it.isNotEmpty() }
        val reply = part.reply.copy(buttons = rows)
        return reply.copy(parts = listOf(part.copy(reply = reply)))
    }

    private suspend fun journal(
        user: CoreUser,
        key: String,
        request: JsonObject,
    ): BotReply {
        val (page, refreshed) =
            try {
                read(user, request) to false
            } catch (issue: ExpenseClarification) {
                if (issue.textKey != "stale" || request.string("cursor") == null) throw issue
                read(user, JsonObject(request - "cursor")) to true
            }
        val account = page.obj("account")
        val entries = page.rows("entries")
        val lines =
            entries.withIndex().groupBy { it.value.string("date") }.flatMap { (date, group) ->
                val day = render.html("journal_day", "date" to render.date(date, account))
                group.map { (index, entry) ->
                    val content = render.entry(page, entry, number = index + 1)
                    if (index == group.first().index) "$day\n\n$content" else content
                }
            }
        val cursor = page.string("cursor")
        val title = render.heading(page, "button.journal")
        val total = render.html("journal_total", "total" to money(page.requiredNumber("total")))
        val buttons =
            if (cursor ==
                null
            ) {
                emptyList()
            } else {
                listOf(listOf(button(user, "$key:next", "next", "journal", request.with("cursor", cursor))))
            }
        val filter = request.obj("filter")
        val switches =
            if (filter.number("person") == null) {
                emptyList()
            } else {
                listOf(
                    listOf("paid", "share").map {
                        val nextFilter = filter.with("role", it)
                        val body = JsonObject(request.filterKeys { field -> field != "cursor" } + ("filter" to nextFilter))
                        button(user, "$key:role:$it", it, "journal", body)
                    },
                )
            }
        val content =
            listOfNotNull(
                render.html("journal_refreshed").takeIf { refreshed },
                title,
                total,
                render.html("journal_reply").takeIf { entries.isNotEmpty() },
            ) + lines.ifEmpty { listOf(render.text("empty_journal")) }
        val link =
            ExpenseLink(
                account.requiredNumber("id"),
                entries.map { EntryLink(requireNotNull(it.string("kind")), it.requiredNumber("id"), it.string("description")) },
                view = "journal",
            )
        return cards.formatted(content, switches + buttons, link)
    }

    private suspend fun button(
        user: CoreUser,
        key: String,
        label: String,
        mode: String,
        body: JsonObject,
    ): Button = cards.button(user, key, render.text("button.$label"), mode, body, clock.instant())

    private suspend fun snapshot(
        user: CoreUser,
        account: Long,
    ) = read(user, request("snapshot", account))

    private suspend fun read(
        user: CoreUser,
        body: JsonObject,
    ): JsonObject = checked(core.request("POST", path(user), body, null))

    private fun checked(reply: theseus.agent.system.RestReply): JsonObject {
        if (reply.successful) return reply.body
        val error = reply.body.obj("error")
        val limit = error.obj("details").string("limit")
        if (limit != null) throw ExpenseClarification(if (limit == "3") "account_limit" else "participant_limit")
        throw ExpenseClarification(
            when (error.string("code")) {
                "confirmation_stale", "invalid_state", "confirmation_required" -> "stale"
                "not_found" -> "account"
                else -> "failed"
            },
        )
    }

    private inline fun guarded(block: () -> BotReply): BotReply =
        try {
            block()
        } catch (issue: ExpenseClarification) {
            BotReply(render.text(issue.textKey))
        }

    private companion object {
        const val MAX_CHOICES = 8
        const val MAX_ACTIVE_ACCOUNTS = 3
        val simpleName = Regex("""[\p{L}][\p{L}0-9_-]*""")
        val descriptionAnswer = Regex("""(?iu)за[\p{Zs}\t]+([\p{L}\p{M}]+(?:[-–—\p{Zs}\t]+[\p{L}\p{M}]+)*)""")
        val expenseWords =
            Regex(
                "(?iuU)\\b(сч[её]т(?:а|у|ом|е|ов|ам|ами|ах|ы)?|общак[а-я]*|складчин[а-я]*|трат[а-я]*|потрат[а-я]*|" +
                    "расход[а-я]*|покупк[а-я]*|возврат[а-я]*|купил[а-я]*|пляж[а-я]*|бензин[а-я]*|скинул[а-я]*|" +
                    "заплати[а-я]*|долж[а-я]*|вернул[а-я]*|" +
                    "подбей итог[а-я]*|кто кому|сколько с меня|отдала|отдал)\\b|" +
                    "(?:^|[:,.;])\\s*[а-яё]+\\s*[-–—:]\\s*\\d+|\\b(?:запиши|добавь)\\b[^?]*\\d",
            )
        val expenseChange =
            Regex(
                """(?iuU)\d|\b(?:запиши|добавь|заплати\p{L}*|оплати\p{L}*|купил\p{L}*|потратил\p{L}*|""" +
                    """вернул\p{L}*|отдал\p{L}*|отдала|скинул\p{L}*|исправь|измени|переименуй|удали|отмени|""" +
                    """архивируй|закрой|открой|верни|перенеси|распредели|раздели|убери|сделай|назначь|создай|заведи)\b""",
            )
        private const val SUM = """(\d+(?:[ \u00a0\u202f]\d{3})*(?:[.,]\d{1,2})?)"""
        val amountAnswer = Regex("""(?iuU)\s*$SUM\s*(?:₽|р|руб|рублей|рубля|рубль)?[.!]?\s*""")
        val negativeAmountAnswer = Regex("""(?iuU)^\s*(?:[-−]\s*|минус\s+)$SUM\s*(?:₽|р|руб|рублей|рубля|рубль)?[.!]?\s*$""")
        val receiptActions = setOf("purchase", "repayment", "edit_purchase", "edit_repayment", "void_purchase", "void_repayment")
        val accountResultText = mapOf("archive" to "archive_done", "reopen" to "reopen_done")
        val editActions = setOf("edit_purchase", "edit_repayment")
        val cancelDraftAnswers = setOf("отмена", "не надо", "нет", "передумал", "передумала")
        val entryActions = editActions + setOf("void_purchase", "void_repayment")
        val entryEdit = Regex("""(?iuU)^\s*(?:измени|исправь|поправь|переименуй)\b""")
        val peopleActions = setOf("rename_person", "leave_person", "return_person", "owner_person")
        val readAccountActions = setOf("view", "journal")
    }
}

private fun ExpenseLink.isDeletionList(): Boolean = view in setOf("accounts", "archive_list") || (view == "choice" && choices.isNotEmpty())

private fun validateDeletion(
    account: JsonObject,
    intent: ExpenseIntent,
    link: ExpenseLink?,
) {
    val current = account.accountChoice()
    if (link?.isDeletionList() == true && current !in link.choices) clarify("delete_list_stale")
    if (!current.matchesDeletion(intent)) clarify("delete_target")
}

private fun entryTarget(
    intent: ExpenseIntent,
    link: ExpenseLink?,
): EntryLink {
    val selected = link?.entry(intent.number)
    if (selected == null || !intent.action.endsWith(selected.kind)) throw ExpenseClarification("entry")
    return selected
}

private fun journalRequest(
    intent: ExpenseIntent,
    snapshot: JsonObject,
    source: Instant,
) = buildJsonObject {
    put("action", "journal")
    put("account", snapshot.obj("account").requiredNumber("id"))
    val drafts = ExpenseDrafts(snapshot, source)
    put(
        "filter",
        buildJsonObject {
            intent.date?.let { put("date", drafts.date(it)) }
            intent.role?.let { put("role", it.lowercase(java.util.Locale.ROOT)) }
            intent.person?.let { put("person", ExpensePeople(snapshot).id(it)) }
        },
    )
}

internal fun request(
    action: String,
    account: Long? = null,
    version: Long? = null,
) = buildJsonObject {
    put("action", action)
    if (account != null) put("account", account)
    if (version != null) put("version", version)
}

private fun path(user: CoreUser) = "/expenses/${user.id}"
