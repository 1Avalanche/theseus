package theseus.agent.expense

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import theseus.agent.core.CoreUser
import theseus.agent.system.BotReply
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Формирует карточку на основе предпросмотра core и сохраняет параметры подтверждения. */
@Suppress("TooManyFunctions") // Черновики и предпросмотры используют один путь подтверждения.
internal class ExpenseConfirmations(
    private val cards: ExpenseCards,
    private val render: ExpenseRender,
    private val clock: Clock,
    private val read: suspend (CoreUser, JsonObject) -> JsonObject,
) {
    suspend fun choose(
        user: CoreUser,
        key: String,
        intent: ExpenseIntent,
        link: ExpenseLink?,
        source: Instant,
        candidates: List<JsonObject>,
    ): BotReply {
        fun label(account: JsonObject): String {
            val base = render.accountLabel(account)
            return if (intent.action == "delete_account") {
                render.text("delete_choice", "account" to base, "id" to account.requiredNumber("id").toString())
            } else {
                base
            }
        }
        val buttons =
            candidates.mapIndexed { index, account ->
                val body =
                    buildJsonObject {
                        put("intent", Json.encodeToJsonElement(ExpenseIntent.serializer(), intent.forChoice(account.accountChoice())))
                        put("account", account.requiredNumber("id"))
                    }
                val mode = if (intent.action == "delete_account") "delete_intent" else "intent"
                listOf(cards.button(user, "$key:choose:$index", label(account), mode, body, source))
            }
        val descriptions =
            candidates.map {
                val state = read(user, request("snapshot", it.requiredNumber("id")))
                render.text(
                    "choice_line",
                    "account" to label(it),
                    "people" to
                        state.rows("people").joinToString(", ") { person ->
                            person.string("name").orEmpty()
                        },
                )
            }
        val choices =
            candidates.map {
                AccountChoice(it.requiredNumber("id"), it.string("name").orEmpty(), it.string("archived_at") == null)
            }
        return cards.formatted(
            listOf("<b>" + render.text("choose") + "</b>") + descriptions.map(::escapeExpenseHtml),
            buttons,
            ExpenseLink(entries = link?.entries.orEmpty(), draft = intent, source = source.toString(), choices = choices, view = "choice"),
        )
    }

    fun missingAmount(
        intent: ExpenseIntent,
        account: Long?,
        source: Instant,
    ): BotReply? {
        val missing = intent.nextMissingAmount() ?: return null
        val question = render.text("purchase_amount", "description" to (missing.description ?: render.text("unnamed_purchase")))
        val pending = ExpenseLink(account, draft = intent, source = source.toString(), view = "draft", expected = "purchase_amount")
        return cards.linked(BotReply(question), pending)
    }

    fun missingPayer(
        intent: ExpenseIntent,
        account: Long,
        source: Instant,
    ): BotReply? {
        if (intent.action != "purchase") return null
        val missing = intent.purchases.firstOrNull { it.payer.isNullOrBlank() } ?: return null
        val question = render.text("purchase_payer", "description" to (missing.description ?: render.text("unnamed_purchase")))
        val pending = ExpenseLink(account, draft = intent, source = source.toString(), view = "draft", expected = "purchase_payer")
        return cards.linked(BotReply(question), pending)
    }

    suspend fun initial(
        user: CoreUser,
        key: String,
        body: JsonObject,
        prompt: String,
        batch: InitialPurchases,
    ): BotReply {
        initialClarification(batch, body.number("account"))?.let { return it }
        return preview(user, key, withInitialPurchases(body, batch), prompt)
    }

    fun withInitialPurchases(
        body: JsonObject,
        batch: InitialPurchases,
    ): JsonObject = JsonObject(body + ("initial_purchases" to batch.purchases(render.text("unnamed_purchase"))))

    fun initialClarification(
        batch: InitialPurchases,
        account: Long?,
    ): BotReply? =
        missingAmount(batch.intent, account, batch.source)
            ?: batch.unknownPayer()?.let { unknown ->
                val draft = batch.intent.copy(names = batch.participants.names, ownerPosition = batch.participants.owner)
                val link =
                    ExpenseLink(
                        account,
                        draft = draft,
                        source = batch.source.toString(),
                        view = "draft",
                        expected = "add_payer",
                        pendingPayer = unknown,
                    )
                cards.linked(BotReply(render.text("add_payer", "name" to unknown)), link)
            }

    suspend fun askParticipantPolicy(
        user: CoreUser,
        key: String,
        addition: PendingParticipantAddition,
    ): BotReply {
        val issued = clock.instant()
        val encoded = Json.encodeToJsonElement(PendingParticipantAddition.serializer(), addition)
        val choices =
            ExpenseHistoryPolicy.entries.map { policy ->
                val body =
                    buildJsonObject {
                        put("addition", encoded)
                        put("include_previous_expenses", policy.includePreviousExpenses)
                    }
                cards.button(
                    user,
                    "$key:history:${policy.textKey}",
                    render.text("button.history.${policy.textKey}"),
                    "participant_policy",
                    body,
                    issued,
                )
            }
        val question = addition.prompt + "\n" + render.text("participant_history")
        val link =
            ExpenseLink(
                account = addition.request.number("account"),
                source = issued.toString(),
                view = "draft",
                expected = "participant_history",
                participantAddition = addition,
            )
        return cards.linked(BotReply(question, listOf(choices)), link)
    }

    suspend fun participantAddition(
        user: CoreUser,
        key: String,
        addition: PendingParticipantAddition,
        policy: ExpenseHistoryPolicy,
    ): BotReply {
        val body = JsonObject(addition.request + ("include_previous_expenses" to JsonPrimitive(policy.includePreviousExpenses)))
        val prompt = addition.prompt + "\n" + render.text("participant_history.${policy.textKey}")
        return preview(user, key, body, prompt)
    }

    @Suppress("CyclomaticComplexMethod") // Карточки строятся из разных вариантов предпросмотра.
    suspend fun preview(
        user: CoreUser,
        key: String,
        body: JsonObject,
        prompt: String? = null,
        entryNumber: Int? = null,
    ): BotReply {
        val beforeWrite = read(user, JsonObject(body + ("preview" to JsonPrimitive(true))))
        val action = body.string("action")
        if (action == "delete_accounts") return group(user, key, body, beforeWrite)
        val snapshot = beforeWrite.obj("snapshot")
        if (action == "delete_account") {
            return confirm(user, key, body, render.deletePreview(snapshot, beforeWrite.requiredNumber("entry_count")))
        }
        val duplicate = beforeWrite.boolean("duplicate")
        val former = beforeWrite["before"] as? JsonObject
        val after = beforeWrite.rows("after")
        val blocks =
            when {
                former != null && after.isNotEmpty() -> render.edit(snapshot, former, after.single(), entryNumber)
                former != null ->
                    listOf(
                        render.heading(snapshot, "void_heading"),
                        render.entry(snapshot, former, number = entryNumber, showDate = true),
                        render.html("void_confirm"),
                    )
                action == "archive" || action == "reopen" -> render.summary(snapshot, "brief") + render.html("${action}_confirm")
                else -> newEntries(snapshot, body, beforeWrite, prompt)
            }
        val confirmed =
            when {
                duplicate -> JsonObject(body + ("force" to JsonPrimitive(true)))
                action == "categorize" -> JsonObject(body + ("entries" to JsonArray(after.map { JsonPrimitive(it.requiredNumber("id")) })))
                else -> body
            }
        val notice = if (duplicate) listOf(render.html("duplicate")) else emptyList()
        return confirm(user, key, confirmed, blocks + notice, duplicate)
    }

    private fun newEntries(
        snapshot: JsonObject,
        body: JsonObject,
        preview: JsonObject,
        prompt: String?,
    ): List<String> {
        val action = body.string("action")
        val entries = preview.rows("after")
        val initial = body.rows("initial_purchases")
        val total = preview.number("batch_total")
        if (initial.isNotEmpty() && (entries.size != initial.size || total == null)) clarify("failed")
        val title =
            if (prompt == null) {
                render.heading(snapshot, "new_operation")
            } else {
                escapeExpenseHtml(prompt)
            }
        val subtotal =
            if (total != null && (initial.isNotEmpty() || entries.size > 1)) {
                listOf(render.html(if (initial.isEmpty()) "batch_total" else "initial_total", "amount" to money(total)))
            } else {
                emptyList()
            }
        val question =
            when {
                action in setOf("purchase", "repayment") || prompt != null -> emptyList()
                action == "categorize" -> listOf(render.html("category_confirm", "name" to body.string("name").orEmpty()))
                else -> listOf(render.html("confirm"))
            }
        val rows = newEntryRows(snapshot, entries, action == "purchase" || initial.isNotEmpty())
        return listOf(title) + rows + subtotal + question
    }

    private fun newEntryRows(
        snapshot: JsonObject,
        entries: List<JsonObject>,
        draft: Boolean,
    ): List<String> {
        val today =
            snapshot.obj("account").string("timezone")?.let { zone ->
                LocalDate.ofInstant(clock.instant(), ZoneId.of(zone)).toString()
            }
        return entries.map { row ->
            val date = row.string("date")
            val showDate = row.string("kind") == "repayment" || (date != null && today != null && date != today)
            render.entry(snapshot, row, showDate = showDate, draft = draft)
        }
    }

    private suspend fun group(
        user: CoreUser,
        key: String,
        body: JsonObject,
        preview: JsonObject,
    ): BotReply {
        val scope = requireNotNull(body.string("scope"))
        require(scope in setOf("all", "archive") && preview.string("scope") == scope)
        val accounts = preview.rows("accounts")
        if (accounts.isEmpty()) return cards.linked(BotReply(render.text("group_empty.$scope")), ExpenseLink(view = "result"))
        val wire = body.with("fingerprint", requireNotNull(preview.string("fingerprint")))
        val label = if (scope == "archive") "archive_clear_confirm" else "delete_confirm"
        val issued = clock.instant()
        val yes = cards.button(user, "$key:confirm", render.text("button.$label"), "confirm", wire, issued)
        return cards.formatted(
            render.groupDeletion(scope, accounts),
            listOf(listOf(yes, cards.cancel(yes))),
            ExpenseLink(source = issued.toString(), view = "confirmation", expected = "button"),
        )
    }

    suspend fun confirm(
        user: CoreUser,
        key: String,
        body: JsonObject,
        blocks: List<String>,
        duplicate: Boolean = false,
    ): BotReply {
        val action = body.string("action")
        val label =
            when {
                duplicate -> "force"
                action == "archive" -> "archive"
                action == "reopen" -> "reopen"
                action == "delete_account" -> "delete_confirm"
                else -> "confirm"
            }
        val issued = clock.instant()
        val yes = cards.button(user, "$key:confirm", render.text("button.$label"), "confirm", body, issued)
        return cards.formatted(
            blocks,
            listOf(listOf(yes, cards.cancel(yes))),
            ExpenseLink(
                body.number("account"),
                source = issued.toString(),
                view = "confirmation",
                expected = "button",
                confirmation = yes.data.substringAfterLast(':'),
            ),
        )
    }
}
