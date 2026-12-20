package theseus.agent.expense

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
@Suppress("TooManyFunctions")
class ExpenseFlow(
    private val core: SystemCore,
    private val store: AgentStore,
    private val clock: Clock,
    texts: Texts = Texts.load("expense/texts.properties"),
) {
    private val render = ExpenseRender(texts)
    private val cards = ExpenseCards(store, render)
    private val confirmations = ExpenseConfirmations(cards, render, clock, ::read)
    internal val intentTool = ExpenseIntentTool()
    internal val route = expenseRouteDefinition()

    internal fun separateTools(
        text: String,
        link: ExpenseLink?,
    ): Boolean = link != null || (allowRouter(text) && expenseWords.containsMatchIn(text))

    internal fun allowRouter(text: String) = !reminderRequest.containsMatchIn(text)

    internal fun context(
        link: ExpenseLink,
        texts: Texts,
    ): String = link.context(texts)

    internal fun accepts(
        calls: List<ToolCall>,
        link: ExpenseLink?,
    ): Boolean = link != null || calls.any { it.name == EXPENSE_TOOL }

    internal suspend fun dispatch(
        user: CoreUser,
        key: String,
        calls: List<ToolCall>,
        link: ExpenseLink?,
        now: Instant,
        text: String,
    ): BotReply {
        val call = calls.singleOrNull()?.takeIf { it.name == EXPENSE_TOOL }
        return when {
            call == null || reminderRequest.containsMatchIn(text) -> BotReply(render.text("details"))
            intentTool.rejectsCreate(calls, text) -> BotReply(render.text("create_clarify"))
            else -> intent(user, key, call.argumentsJson, link, now, allowDelete = intentTool.deleteRequested(text))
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

    internal suspend fun continueSplit(
        user: CoreUser,
        event: String,
        text: String,
        linked: ExpenseLink?,
        previous: String?,
    ): BotReply? {
        if (text.trim().trimEnd('.', '!').normalizedExpenseName() != "на всех") return null
        val link = linked ?: previous?.let { store.expenseDraft(user, it) } ?: return null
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
        previous: String?,
    ): BotReply? {
        val sourceLink = linked ?: previous?.let { store.expenseDraft(user, it) } ?: return null
        val draft = sourceLink.draft ?: return null
        val selected = sourceLink.choices.resolve(text) ?: return null
        val source = sourceLink.source?.let(Instant::parse) ?: return null
        if (source.plus(Duration.ofHours(1)) <= clock.instant()) return BotReply(render.text("stale"))
        return runIntent(user, event, draft.copy(account = null), ExpenseLink(selected.id, sourceLink.entries), source)
    }

    internal suspend fun categoryContext(
        user: CoreUser,
        link: ExpenseLink?,
    ): String? {
        val ids = link?.account?.let(::listOf) ?: read(user, request("accounts")).rows("accounts").map { it.requiredNumber("id") }
        val accounts =
            ids.map { snapshot(user, it) }.mapNotNull { state ->
                val names = state.rows("categories").mapNotNull { it.string("name") }
                if (names.isEmpty()) null else state.obj("account").string("name") to names
            }
        return accounts.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) }
    }

    suspend fun sent(
        userId: Long,
        chatId: Long,
        message: Long,
        key: String?,
    ) = cards.sent(userId, chatId, message, key)

    internal suspend fun intent(
        user: CoreUser,
        key: String,
        raw: String,
        link: ExpenseLink?,
        now: Instant,
        allowDelete: Boolean = false,
    ): BotReply {
        val intent =
            runCatching { expenseJson.decodeFromString<ExpenseIntent>(raw) }.getOrNull()
                ?: return BotReply(render.text("details"))
        if (intent.action == "delete_account" && !allowDelete) return BotReply(render.text("delete_explicit"))
        val source = link?.source?.let(Instant::parse) ?: now
        return try {
            runIntent(user, key, intent, link, source)
        } catch (issue: ExpenseClarification) {
            val draft = ExpenseLink(link?.account, link?.entries.orEmpty(), intent, source.toString())
            cards.linked(BotReply(render.text(issue.textKey)), draft)
        } catch (_: DateTimeException) {
            BotReply(render.text("details"))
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
                if (cards.cancelled(user, token)) return@guarded BotReply(render.text("cancelled"))
                if (data[1] == "n" && !cards.submitted(token)) {
                    cards.cancelled(user, token, set = true)
                    return@guarded BotReply(render.text("cancelled"))
                }
                return@guarded commit(user, input.id, token, issued, body)
            }
            showCard(user, input.id, mode, body, issued)
        }

    private suspend fun showCard(
        user: CoreUser,
        event: String,
        mode: String?,
        body: JsonObject,
        issued: Instant,
    ): BotReply =
        when (mode) {
            "intent" -> selectedIntent(user, event, body, issued)
            "preview" -> confirmations.preview(user, event, body)
            "view" -> summary(user, event, snapshot(user, body.requiredNumber("account")), body.string("view") ?: "brief")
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

    private suspend fun selectAccount(
        user: CoreUser,
        key: String,
        intent: ExpenseIntent,
        link: ExpenseLink?,
        source: Instant,
    ): BotReply {
        if (intent.action == "delete_account" && link?.account == null && intent.account.isNullOrBlank()) {
            return BotReply(render.text("delete_target"))
        }
        val candidates = accountCandidates(user, intent, link)
        if (candidates.isEmpty()) {
            val reply = if (intent.account == null) render.text("empty") else render.text("account")
            return cards.linked(BotReply(reply), ExpenseLink(draft = intent, source = source.toString()))
        }
        if (candidates.size > 1) return confirmations.choose(user, key, intent, link, source, candidates)
        val selected = candidates.single().requiredNumber("id")
        return try {
            onAccount(user, key, intent, snapshot(user, selected), link, source)
        } catch (issue: ExpenseClarification) {
            cards.linked(BotReply(render.text(issue.textKey)), ExpenseLink(selected, link?.entries.orEmpty(), intent, source.toString()))
        }
    }

    private suspend fun accountCandidates(
        user: CoreUser,
        intent: ExpenseIntent,
        link: ExpenseLink?,
    ): List<JsonObject> {
        val named = intent.account?.normalizedExpenseName()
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

    private suspend fun selectedIntent(
        user: CoreUser,
        key: String,
        body: JsonObject,
        source: Instant,
    ): BotReply {
        val intent = Json.decodeFromJsonElement(ExpenseIntent.serializer(), body.obj("intent"))
        val link = ExpenseLink(body.requiredNumber("account"))
        return runIntent(user, key, intent.copy(account = null), link, source)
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
        val name = intent.name ?: intent.account ?: throw ExpenseClarification("details")
        val names = intent.names.map { if (it.normalizedExpenseName() == "я") user.name ?: it else it }
        val position = intent.ownerPosition ?: intent.names.indexOfFirst { it.normalizedExpenseName() == "я" }.takeIf { it >= 0 }
        val body =
            buildJsonObject {
                put("action", "create")
                put("name", name)
                put("names", JsonArray(names.map(::JsonPrimitive)))
                put("owner_position", position)
                link?.draft?.takeIf { it.action != "create" }?.let {
                    put("_draft", Json.encodeToJsonElement(ExpenseIntent.serializer(), it))
                    put("_source", source.toString())
                }
            }
        return confirmations.confirm(user, key, body, render.text("create", "name" to name, "people" to names.joinToString(", ")))
    }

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
        val body = mutation(user, intent, snapshot, link, source)
        if (intent.action in peopleActions || intent.action == "category") {
            val label = intent.name ?: intent.person ?: throw ExpenseClarification("person")
            return confirmations.confirm(user, key, body, render.text("person_change", "name" to label))
        }
        return confirmations.preview(user, key, JsonObject(body + ("version" to JsonPrimitive(account.requiredNumber("version")))))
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
        return confirmations.confirm(user, key, body, render.text("archived_draft", "name" to account.string("name").orEmpty()))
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
                    if (intent.purchases.isEmpty()) clarify("details")
                    put("purchases", JsonArray(intent.purchases.map { drafts.purchase(it, old) }))
                }
                "repayment", "edit_repayment" ->
                    put(
                        "repayment",
                        drafts.repayment(intent.repayment ?: clarify("details"), old),
                    )
                "rename_person", "leave_person", "return_person", "owner_person" ->
                    put(
                        "entry",
                        ExpensePeople(snapshot).id(
                            intent.person ?: clarify("person"),
                        ),
                    )
                "categorize" -> {
                    put("name", intent.category ?: intent.name ?: clarify("category"))
                    if (intent.numbers.isNotEmpty()) {
                        val ids =
                            intent.numbers.map { number ->
                                entryTarget(intent.copy(action = "edit_purchase", number = number), link).id
                            }
                        put("entries", JsonArray(ids.map(::JsonPrimitive)))
                    } else {
                        put("names", JsonArray(intent.names.map(::JsonPrimitive)))
                    }
                }
                "archive", "reopen", "delete_account", "void_purchase", "void_repayment", "category", "add_person" -> Unit
                else -> clarify("details")
            }
        }
    }

    private suspend fun commit(
        user: CoreUser,
        event: String,
        token: UUID,
        issued: Instant,
        body: JsonObject,
    ): BotReply {
        if (issued.plus(Duration.ofHours(1)) <= clock.instant() && !cards.submitted(token)) throw ExpenseClarification("stale")
        val wire = JsonObject(body.filterKeys { !it.startsWith('_') }).with("confirmed_at", issued.toString())
        val (result, cached) = cards.submit(user, "expense:$token:apply", wire, core)
        val account = body.number("account")
        val error = result.body.obj("error").string("code")
        if (account != null && error in setOf("confirmation_stale", "invalid_state")) {
            return summary(user, event, snapshot(user, account), "brief", prefix = render.text("stale"))
        }
        val reply = checked(result)
        val draft = body["_draft"] as? JsonObject
        val targetId = reply.obj("account").number("id")
        if (cached && targetId != null) snapshot(user, targetId)
        return when {
            reply.boolean("deleted") -> BotReply(render.text("delete_deleted"))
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
            else -> summary(user, event, reply, "brief", prefix = render.text("saved"))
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
        if (!read(user, request("monthly_status", account)).boolean("pending")) return BotReply(render.text("monthly_done"))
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
        return BotReply(render.text(if (saved.boolean("kept")) "monthly_kept" else "monthly_done"))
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
        }
        return BotReply(if (accounts.isEmpty()) render.text("empty") else title, rows)
    }

    private suspend fun archiveMatches(
        user: CoreUser,
        name: String,
    ): List<JsonObject> {
        val matches = mutableListOf<JsonObject>()
        var cursor: String? = null
        do {
            val page = read(user, request("archive_list").with("cursor", cursor))
            matches += page.rows("accounts").filter { it.string("name")?.normalizedExpenseName() == name }
            cursor = page.string("cursor")
        } while (cursor != null && matches.size < MAX_CHOICES)
        return matches.take(MAX_CHOICES)
    }

    private suspend fun summary(
        user: CoreUser,
        key: String,
        snapshot: JsonObject,
        view: String,
        prefix: String? = null,
    ): BotReply {
        val account = snapshot.obj("account")
        val id = account.requiredNumber("id")
        val views =
            listOf("brief", "category", "person", "date").chunked(2).map { row ->
                row.map {
                    button(user, "$key:view:$it", it, "view", request("snapshot", id).with("view", it))
                }
            }
        val archived = account.string("archived_at") != null
        val action = if (archived) "reopen" else "archive"
        val list =
            listOf(
                button(user, "$key:journal", "journal", "journal", request("journal", id)),
                button(user, "$key:$action", action, "preview", request(action, id, account.requiredNumber("version"))),
            )
        val content = listOfNotNull(prefix, render.summary(snapshot, view)).joinToString("\n")
        val links =
            drilldowns(snapshot, view).take(MAX_CHOICES).mapIndexed { index, (label, filter) ->
                val body = JsonObject(request("journal", id) + ("filter" to filter))
                listOf(cards.button(user, "$key:drill:$index", label, "journal", body, clock.instant()))
            }
        val delete =
            button(user, "$key:delete", "delete_account", "preview", request("delete_account", id, account.requiredNumber("version")))
        return cards.linked(BotReply(content, views + listOf(list) + links + listOf(listOf(delete))), ExpenseLink(id))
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
        val lines = entries.mapIndexed { index, entry -> "${index + 1}. ${render.entry(page, entry)}" }
        val cursor = page.string("cursor")
        val header = render.text("journal", "name" to account.string("name").orEmpty(), "total" to money(page.requiredNumber("total")))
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
            listOfNotNull(render.text("journal_refreshed").takeIf { refreshed }, header) +
                lines.ifEmpty { listOf(render.text("empty_journal")) }
        val link =
            ExpenseLink(account.requiredNumber("id"), entries.map { EntryLink(requireNotNull(it.string("kind")), it.requiredNumber("id")) })
        return cards.linkedJournal(content, switches + buttons, link)
    }

    private fun drilldowns(
        snapshot: JsonObject,
        view: String,
    ): List<Pair<String, JsonObject>> =
        when (view) {
            "category" ->
                snapshot.rows("by_category").map {
                    val category = it.obj("category")
                    val id = category.number("id")
                    (category.string("name") ?: render.text("uncategorized")) to
                        buildJsonObject {
                            if (id == null) put("uncategorized", true) else put("category", id)
                        }
                }
            "date" ->
                snapshot.rows("by_date").map {
                    val date = it.string("date").orEmpty()
                    date to buildJsonObject { put("date", date) }
                }
            "person" ->
                snapshot.rows("balances").map {
                    val id = it.requiredNumber("person")
                    ExpensePeople(snapshot).label(id) to buildJsonObject { put("person", id) }
                }
            else -> emptyList()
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
        val reminderRequest = Regex("(?iuU)(^\\s*напомни\\b|\\bнапоминани[а-я]+\\b)")
        val expenseWords =
            Regex(
                "(?iuU)\\b(сч[её]т[а-я]*|общак[а-я]*|складчин[а-я]*|трат[а-я]*|потрат[а-я]*|" +
                    "расход[а-я]*|купил[а-я]*|пляж[а-я]*|бензин[а-я]*|скинул[а-я]*|заплати[а-я]*|долж[а-я]*|вернул[а-я]*|" +
                    "подбей итог[а-я]*|кто кому|сколько с меня|отдала|отдал)\\b|" +
                    "^\\s*[а-яё]+\\s*[-–—:]\\s*\\d+",
            )
        val entryActions = setOf("edit_purchase", "edit_repayment", "void_purchase", "void_repayment")
        val peopleActions = setOf("add_person", "rename_person", "leave_person", "return_person", "owner_person")
        val readAccountActions = setOf("view", "journal", "delete_account")
    }
}

private fun entryTarget(
    intent: ExpenseIntent,
    link: ExpenseLink?,
): EntryLink {
    val rows = link?.entries.orEmpty()
    val selected = if (intent.number == null) rows.singleOrNull() else rows.getOrNull(intent.number - 1)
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
            intent.category?.let {
                if (it.normalizedExpenseName() == "без категории") put("uncategorized", true) else put("category", drafts.category(it))
            }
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
