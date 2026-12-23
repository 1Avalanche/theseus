package theseus.agent.expense

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import theseus.agent.llm.ToolCall
import theseus.agent.llm.ToolDefinition
import theseus.agent.texts.Texts
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

internal const val EXPENSE_TOOL = "expense_intent"
internal val expenseJson = Json { ignoreUnknownKeys = true }

/** Создание доступно только по явной просьбе в текущей реплике. */
internal class ExpenseIntentTool {
    private val full = expenseDefinition()
    private val actions =
        (
            full.parameters
                .obj("properties")
                .obj("action")
                .getValue("enum") as JsonArray
        ).toSet()

    fun definition() = full

    /** Допускаем предпросмотр по фактам из текущей реплики, даже если тема не распознана шаблоном. */
    fun groundedPreview(
        call: ToolCall,
        text: String,
    ): Boolean {
        val intent = call.expenseIntent() ?: return false
        val words = text.normalizedExpenseName().split(Regex("""[^\p{L}\d]+""")).filter { it.isNotBlank() }
        val amounts =
            Regex("""\d+(?:[ \u00a0\u202f]\d{3})*(?:[.,]\d{1,2})?""")
                .findAll(text)
                .mapNotNull {
                    runCatching { expenseKopecks(it.value, null) }.getOrNull()
                }.toMutableList()
        return when (intent.action) {
            "add_person" -> {
                val names = intent.names.ifEmpty { listOfNotNull(intent.name ?: intent.person) }
                names.isNotEmpty() &&
                    names.all { name ->
                        val normalized = (name.markedOwner() ?: name).normalizedExpenseName()
                        normalized in words || (normalized.contains(' ') && text.contains(normalized, ignoreCase = true))
                    }
            }
            "purchase" ->
                intent.purchases.isNotEmpty() &&
                    intent.purchases.all { item ->
                        if (item.amount.isNullOrBlank()) {
                            item.hasPayerIn(words)
                        } else {
                            runCatching { expenseKopecks(item.amount, null) }.getOrNull()?.let(amounts::remove) == true
                        }
                    }
            "repayment" -> intent.repayment?.amount?.let { runCatching { expenseKopecks(it, null) }.getOrNull() } in amounts
            else -> false
        }
    }

    private fun PurchaseIntent.hasPayerIn(words: List<String>) = payer?.normalizedExpenseName() in words && !description.isNullOrBlank()

    fun approvedAction(call: ToolCall): String? = call.expenseIntent()?.action?.takeIf { JsonPrimitive(it) in actions }

    fun rejectsCreate(
        calls: List<ToolCall>,
        text: String,
        naming: Boolean = false,
    ): Boolean {
        val call = calls.singleOrNull()?.takeIf { it.name == EXPENSE_TOOL } ?: return false
        if (approvedAction(call) != "create") return false
        val draft = call.expenseIntent() ?: return true
        val name = draft.name ?: draft.account
        val named = !name.isNullOrBlank() && text.contains(name, ignoreCase = true)
        return !requestsAccount(text) && !(named && naming) && !draft.describesNewGroup(text)
    }
}

internal fun expenseDefinition() =
    ToolDefinition(
        EXPENSE_TOOL,
        Texts.resourceText("expense/intent.md").trim(),
        Json.parseToJsonElement(Texts.resourceText("expense/intent.json")).jsonObject,
    )

@Serializable
internal data class ExpenseIntent(
    val action: String,
    val account: String? = null,
    val name: String? = null,
    val names: List<String> = emptyList(),
    val ownerPosition: Int? = null,
    val purchases: List<PurchaseIntent> = emptyList(),
    val repayment: RepaymentIntent? = null,
    val person: String? = null,
    val number: Int? = null,
    val numbers: List<Int> = emptyList(),
    val view: String? = null,
    val category: String? = null,
    val date: String? = null,
    val role: String? = null,
    val accountStatus: ExpenseAccountStatus? = null,
)

@Serializable
internal data class PurchaseIntent(
    val description: String? = null,
    val amount: String? = null,
    val currency: String? = null,
    val perParticipant: Boolean? = null,
    val payer: String? = null,
    val people: List<String>? = null,
    val all: Boolean = false,
    val except: List<String> = emptyList(),
    val count: Int? = null,
    val date: String? = null,
    val category: String? = null,
    val unequal: Boolean = false,
    val splitEvidence: String? = null,
)

@Serializable
internal data class RepaymentIntent(
    val amount: String? = null,
    val currency: String? = null,
    val from: String? = null,
    val to: String? = null,
    val date: String? = null,
)

@Serializable
internal data class ExpenseLink(
    val account: Long? = null,
    val entries: List<EntryLink> = emptyList(),
    val draft: ExpenseIntent? = null,
    val source: String? = null,
    val choices: List<AccountChoice> = emptyList(),
    val view: String? = null,
    val expected: String? = null,
    val confirmation: String? = null,
    val pendingPayer: String? = null,
    val participantAddition: PendingParticipantAddition? = null,
) {
    fun isFresh(now: Instant): Boolean = source?.let { Instant.parse(it).plus(java.time.Duration.ofHours(1)).isAfter(now) } == true

    fun entry(number: Int?): EntryLink? {
        if (number == null) return entries.singleOrNull()
        return entries.withIndex().firstOrNull { (index, row) -> (row.number ?: index + 1) == number }?.value
    }
}

@Serializable
internal data class AccountChoice(
    val id: Long,
    val name: String,
    val active: Boolean,
) {
    val status: ExpenseAccountStatus get() = if (active) ExpenseAccountStatus.ACTIVE else ExpenseAccountStatus.ARCHIVED
}

internal fun JsonObject.accountChoice() = AccountChoice(requiredNumber("id"), string("name").orEmpty(), string("archived_at") == null)

internal fun AccountChoice.matchesDeletion(intent: ExpenseIntent): Boolean =
    (intent.account == null || name.normalizedExpenseName() == intent.account.normalizedExpenseName()) &&
        (intent.accountStatus == null || status == intent.accountStatus)

internal fun ExpenseIntent.forChoice(choice: AccountChoice): ExpenseIntent =
    if (action == "delete_account") copy(account = choice.name, accountStatus = choice.status) else copy(account = null)

/** Номер и статус относятся к порядку именно выданного списка. */
internal fun List<AccountChoice>.resolve(text: String): AccountChoice? {
    val answer = text.normalizedExpenseName().trimEnd('.', '!')
    if (answer.isBlank()) return null
    val match = accountAnswer.matchEntire(answer)
    if (match == null) return singleOrNull { it.name.normalizedExpenseName() == answer }
    val ordinal = match.groupValues[1]
    val position =
        when (ordinal) {
            "первому", "первый" -> 0
            "второму", "второй" -> 1
            "третьему", "третий" -> 2
            else -> ordinal.toIntOrNull()?.minus(1)
        }
    val status = match.groupValues[2]
    val eligible = { candidate: AccountChoice ->
        status.isEmpty() || candidate.active == (status.startsWith("актив") || status.startsWith("открыт"))
    }
    return if (position == null) singleOrNull(eligible) else getOrNull(position)?.takeIf(eligible)
}

private val accountAnswer =
    Regex(
        "(?:к\\s+)?(?:(\\d+|первому|первый|второму|второй|третьему|третий)(?:\\s*,?\\s*)?)?" +
            "(активному|активный|открытому|открытый|архивному|архивный)?",
    )

@Serializable
internal data class EntryLink(
    val kind: String,
    val id: Long,
    val description: String? = null,
    val number: Int? = null,
)

internal class ExpenseClarification(
    val textKey: String,
) : IllegalArgumentException()

internal class ExpenseAccessRevoked : IllegalStateException()

internal fun clarify(key: String): Nothing = throw ExpenseClarification(key)

internal fun ExpenseLink?.awaitsName(now: Instant): Boolean = this?.expected == "account_name" && draft?.action == "create" && isFresh(now)

internal fun ExpenseLink.context(
    texts: Texts,
    quoted: Boolean,
): String {
    val data =
        buildJsonObject {
            view?.let { put("last_view", it) }
            expected?.let { put("expected", it) }
            if (entries.isNotEmpty()) put("entries", JsonArray(entries.map { JsonPrimitive(it.kind) }))
            if (quoted && entries.any { it.description != null }) {
                put(
                    "numbered_entries",
                    JsonArray(
                        entries.mapIndexedNotNull { index, entry ->
                            entry.description?.let { description ->
                                buildJsonObject {
                                    put("number", entry.number ?: index + 1)
                                    put("description", description)
                                }
                            }
                        },
                    ),
                )
            }
            if (choices.isNotEmpty()) {
                put(
                    "visible",
                    JsonArray(
                        choices.mapIndexed { index, choice ->
                            buildJsonObject {
                                put("position", index + 1)
                                put("name", choice.name)
                                put("status", if (choice.active) "active" else "archived")
                            }
                        },
                    ),
                )
            }
            draft?.let { put("pending", Json.encodeToJsonElement(ExpenseIntent.serializer(), it)) }
        }
    return texts.get(contextKey(quoted), mapOf("view" to data.toString()))
}

private fun ExpenseLink.contextKey(quoted: Boolean): String =
    when {
        !quoted -> "context.expense_recent"
        account != null && entries.size == 1 -> "context.expense_entry_reply"
        account != null -> "context.expense_bound_reply"
        else -> "context.expense_reply"
    }

internal fun String.normalizedExpenseName() = trim().lowercase(Locale.ROOT).replace('ё', 'е')

private val rublesPattern = Regex("""([0-9]+|[0-9]{1,3}(?:[ \u00A0\u202F][0-9]{3})+)(?:[,.]([0-9]{1,2}))?""")

internal fun expenseKopecks(
    amount: String,
    currency: String?,
): Long {
    if (currency != null && currency.normalizedExpenseName() !in setOf("rub", "₽")) clarify("currency")
    val parts = rublesPattern.matchEntire(amount.trim()) ?: clarify("amount")
    val integer = parts.groupValues[1].filter { it in '0'..'9' }.trimStart('0')
    return (integer + parts.groupValues[2].padEnd(2, '0')).toLongOrNull()
        ?: clarify("amount")
}

internal class ExpensePeople(
    private val snapshot: JsonObject,
) {
    private val rows = snapshot.rows("people")

    fun ids(names: List<String>) = names.map(::id)

    fun id(name: String): Long {
        val normalized = name.normalizedExpenseName()
        if (name.isSelf()) return ownerId() ?: clarify("owner")
        val candidates =
            rows.filter {
                it.string("name")?.normalizedExpenseName() == normalized ||
                    it.string("name")?.markedOwner()?.normalizedExpenseName() == normalized ||
                    label(it).normalizedExpenseName() == normalized
            }
        return candidates.singleOrNull()?.number("id") ?: throw ExpenseClarification("person")
    }

    fun label(id: Long): String = rows.firstOrNull { it.number("id") == id }?.let(::label).orEmpty()

    fun active(): List<Long> = rows.filter { it.boolean("active") }.map { it.requiredNumber("id") }

    private fun label(row: JsonObject): String {
        val name = row.string("name").orEmpty()
        val duplicates = rows.filter { it.string("name")?.normalizedExpenseName() == name.normalizedExpenseName() }
        val index = duplicates.indexOf(row)
        return if (duplicates.size == 1) name else "$name #${index + 1}"
    }

    fun ownerId(): Long? =
        snapshot.obj("account").number("owner_participant")
            ?: rows.singleOrNull { it.string("name")?.markedOwner() != null }?.number("id")
}

internal class ExpenseDrafts(
    private val account: JsonObject,
    private val source: Instant,
) {
    private val people = ExpensePeople(account)
    private val zone = ZoneId.of(requireNotNull(account.obj("account").string("timezone")))
    private val day = source.atZone(zone).toLocalDate()
    private val membersChanged = account.obj("account").string("members_changed_at")?.let { Instant.parse(it).atZone(zone).toLocalDate() }

    fun purchase(
        item: PurchaseIntent,
        before: JsonObject? = null,
    ): JsonObject {
        if (item.unequal) throw ExpenseClarification("unequal")
        val date = item.date?.let(::date) ?: before?.string("date") ?: day.toString()
        val description = item.description?.takeIf { it.isNotBlank() } ?: before?.string("description") ?: clarify("purchase_description")
        val payer = item.payer?.takeIf { it.isNotBlank() }?.let(people::id) ?: before?.number("payer") ?: clarify("purchase_who_paid")
        val amount = item.amount?.let { expenseKopecks(it, item.currency) } ?: before?.number("kopecks") ?: clarify("purchase_how_much")
        val split = split(item, before, date)
        return buildJsonObject {
            put("description", description)
            put("date", date)
            put("payer", payer)
            put("kopecks", amount)
            put("per_participant", item.perParticipant ?: (before?.boolean("per_participant") == true))
            put("people", kotlinx.serialization.json.JsonArray(split.map(::JsonPrimitive)))
            put("category", before?.number("category"))
        }
    }

    fun repayment(
        item: RepaymentIntent,
        before: JsonObject? = null,
    ): JsonObject =
        buildJsonObject {
            put("date", item.date?.let(::date) ?: before?.string("date") ?: day.toString())
            put("from", item.from?.takeIf { it.isNotBlank() }?.let(people::id) ?: before?.number("from") ?: clarify("repayment_from"))
            put("to", item.to?.takeIf { it.isNotBlank() }?.let(people::id) ?: before?.number("to") ?: clarify("repayment_to"))
            val kopecks =
                item.amount
                    ?.takeIf { it.isNotBlank() }
                    ?.let { expenseKopecks(it, item.currency) }
                    ?: before?.number("kopecks")
                    ?: clarify("repayment_how_much")
            if (kopecks == 0L) clarify("repayment_amount")
            put("kopecks", kopecks)
        }

    fun date(input: String): String =
        when (input.normalizedExpenseName()) {
            "today", "сегодня" -> day.toString()
            "yesterday", "вчера" -> day.minusDays(1).toString()
            else -> LocalDate.parse(input).toString()
        }

    private fun split(
        item: PurchaseIntent,
        before: JsonObject?,
        date: String,
    ): List<Long> {
        val selected =
            when {
                item.people != null -> people.ids(item.people)
                before != null && !item.all && item.except.isEmpty() -> before.rows("shares").map { it.requiredNumber("person") }
                membersChanged != null && LocalDate.parse(date) < membersChanged -> clarify("backdated")
                else -> people.active()
            }
        val excluded = people.ids(item.except)
        val remaining = applyExclusions(selected, excluded, item.people != null)
        val unique = selected.distinct().size == selected.size && excluded.distinct().size == excluded.size
        val countMatches = item.count == null || item.count == remaining.size
        if (!unique) clarify("split")
        if (remaining.isEmpty() || !countMatches) clarify("split")
        return remaining
    }

    private fun applyExclusions(
        selected: List<Long>,
        excluded: List<Long>,
        explicit: Boolean,
    ): List<Long> {
        if (excluded.isEmpty()) return selected
        if (!explicit) {
            if (!selected.containsAll(excluded)) clarify("split")
            return selected - excluded.toSet()
        }
        val active = people.active().toSet()
        if (!active.containsAll(excluded)) clarify("split")
        if (selected.toSet() == active) return selected - excluded.toSet()
        if (selected.toSet() != active - excluded.toSet()) clarify("split")
        return selected
    }
}
