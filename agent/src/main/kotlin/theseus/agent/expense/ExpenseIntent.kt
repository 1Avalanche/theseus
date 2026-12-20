package theseus.agent.expense

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import theseus.agent.llm.ToolDefinition
import theseus.agent.texts.Texts
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

internal const val EXPENSE_TOOL = "expense_intent"
internal const val EXPENSE_ROUTE = "route_expense"
internal val expenseJson = Json { ignoreUnknownKeys = true }

internal fun expenseDefinition() =
    ToolDefinition(
        EXPENSE_TOOL,
        Texts.resourceText("expense/intent.md").trim(),
        Json.parseToJsonElement(Texts.resourceText("expense/intent.json")).jsonObject,
    )

internal fun expenseRouteDefinition() =
    ToolDefinition(
        EXPENSE_ROUTE,
        Texts.resourceText("expense/route.md").trim(),
        Json.parseToJsonElement("""{"type":"object","properties":{}}""").jsonObject,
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
)

@Serializable
internal data class EntryLink(
    val kind: String,
    val id: Long,
)

internal class ExpenseClarification(
    val textKey: String,
) : IllegalArgumentException()

internal fun clarify(key: String): Nothing = throw ExpenseClarification(key)

internal fun ExpenseLink.context(texts: Texts): String =
    if (draft != null) {
        texts.get("context.expense_draft", mapOf("draft" to Json.encodeToString(draft)))
    } else {
        texts.get("context.expense_reply")
    }

internal fun String.normalizedExpenseName() = trim().lowercase(Locale.ROOT).replace('ё', 'е')

private val rublesPattern = Regex("""([0-9]+|[0-9]{1,3}(?:[ \u00A0\u202F][0-9]{3})+)(?:[,.]([0-9]{1,2}))?""")

internal fun expenseKopecks(
    amount: String,
    currency: String?,
): Long {
    if (currency != null && currency.normalizedExpenseName() != "rub") clarify("currency")
    val parts = rublesPattern.matchEntire(amount.trim()) ?: clarify("amount")
    val integer = parts.groupValues[1].filter { it in '0'..'9' }.trimStart('0')
    return (integer + parts.groupValues[2].padEnd(2, '0')).toLongOrNull()?.takeIf { it > 0 }
        ?: clarify("amount")
}

internal class ExpensePeople(
    private val snapshot: JsonObject,
) {
    private val rows = snapshot.rows("people")

    fun ids(names: List<String>) = names.map(::id)

    fun id(name: String): Long {
        val normalized = name.normalizedExpenseName()
        if (normalized in self) return snapshot.obj("account").number("owner_participant") ?: throw ExpenseClarification("owner")
        val candidates =
            rows.filter {
                it.string("name")?.normalizedExpenseName() == normalized ||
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

    private companion object {
        val self = setOf("я", "меня", "мне", "мной", "мною")
    }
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
        val split = split(item, before, date)
        return buildJsonObject {
            put("description", item.description ?: before?.string("description") ?: missing())
            put("date", date)
            put("payer", item.payer?.let(people::id) ?: before?.number("payer") ?: missing())
            put("kopecks", item.amount?.let { expenseKopecks(it, item.currency) } ?: before?.number("kopecks") ?: missing())
            put("per_participant", item.perParticipant ?: (before?.boolean("per_participant") == true))
            put("people", kotlinx.serialization.json.JsonArray(split.map(::JsonPrimitive)))
            put("category", purchaseCategory(item.category, before))
        }
    }

    fun repayment(
        item: RepaymentIntent,
        before: JsonObject? = null,
    ): JsonObject =
        buildJsonObject {
            put("date", item.date?.let(::date) ?: before?.string("date") ?: day.toString())
            put("from", item.from?.let(people::id) ?: before?.number("from") ?: missing())
            put("to", item.to?.let(people::id) ?: before?.number("to") ?: missing())
            put("kopecks", item.amount?.let { expenseKopecks(it, item.currency) } ?: before?.number("kopecks") ?: missing())
        }

    fun category(name: String): Long =
        account
            .rows("categories")
            .singleOrNull { it.string("name")?.normalizedExpenseName() == name.normalizedExpenseName() }
            ?.number("id") ?: throw ExpenseClarification("category")

    private fun purchaseCategory(
        name: String?,
        before: JsonObject?,
    ): Long? =
        when (name?.normalizedExpenseName()) {
            null -> before?.number("category")
            "без категории" -> null
            else -> category(requireNotNull(name))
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
                item.all && membersChanged != null && LocalDate.parse(date) < membersChanged -> clarify("backdated")
                item.all -> people.active()
                before != null -> before.rows("shares").map { it.requiredNumber("person") }
                else -> clarify("split")
            }
        val excluded = people.ids(item.except)
        val remaining = selected - excluded.toSet()
        val unique = selected.distinct().size == selected.size && excluded.distinct().size == excluded.size
        val countMatches = item.count == null || item.count == remaining.size
        if (!unique || excluded.any { it !in selected }) clarify("split")
        if (remaining.isEmpty() || !countMatches) clarify("split")
        return remaining
    }

    private fun missing(): Nothing = throw ExpenseClarification("details")
}
