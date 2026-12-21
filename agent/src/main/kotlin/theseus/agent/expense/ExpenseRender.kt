package theseus.agent.expense

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import theseus.agent.texts.Texts
import java.math.BigDecimal
import java.text.NumberFormat
import java.util.Locale

internal class ExpenseRender(
    private val texts: Texts,
) {
    fun confirmationPrompt(
        action: String?,
        duplicate: Boolean,
        category: String,
    ): String =
        when (action) {
            "archive" -> text("archive_confirm")
            "reopen" -> text("reopen_confirm")
            "void_purchase", "void_repayment" -> text("void_confirm")
            "categorize" -> text("category_confirm", "name" to category)
            else -> text(if (duplicate) "duplicate" else "confirm")
        }

    fun text(
        key: String,
        vararg fields: Pair<String, String>,
    ): String = texts.get(key, fields.toMap())

    fun accountLabel(account: JsonObject): String =
        text(
            "account_line",
            "name" to account.string("name").orEmpty(),
            "date" to account.string("created_at").orEmpty().substringBefore('T'),
            "state" to text(if (account.string("archived_at") == null) "active" else "archived"),
        )

    fun groupDeletion(
        scope: String,
        accounts: List<JsonObject>,
    ): List<String> {
        val names = accounts.associateWith { it.string("name").orEmpty().replace(Regex("[\\p{Cc}\\p{Zl}\\p{Zp}]+"), " ") }
        val counts = names.values.groupingBy { it.normalizedExpenseName() }.eachCount()

        fun section(
            key: String,
            active: Boolean,
        ): List<String> {
            val entries =
                accounts.filter { (it.string("archived_at") == null) == active }.map {
                    val name = names.getValue(it)
                    val label =
                        if (counts[name.normalizedExpenseName()] == 1) {
                            name
                        } else {
                            text("delete_choice", "account" to name, "id" to it.requiredNumber("id").toString())
                        }
                    "• $label"
                }
            return listOf(text(key)) + entries.ifEmpty { listOf(text("group_empty_section")) }
        }
        return listOf(text("group_title.$scope")) +
            (if (scope == "all") section("group_active", true) else emptyList()) +
            section("group_archive", false) + listOf(text("group_warning.$scope"))
    }

    fun summary(
        snapshot: JsonObject,
        view: String,
    ): String {
        val name = snapshot.obj("account").string("name").orEmpty()
        val count = snapshot.requiredNumber("count")
        val header =
            text(
                "summary",
                "name" to name,
                "total" to money(snapshot.requiredNumber("total")),
                "count" to count.toString(),
                "people" to snapshot.rows("people").size.toString(),
            )
        val people = ExpensePeople(snapshot)
        val lines =
            when (view) {
                "category" ->
                    snapshot.rows("by_category").map {
                        text(
                            "subtotal",
                            "name" to (it.obj("category").string("name") ?: text("uncategorized")),
                            "total" to money(it.requiredNumber("kopecks")),
                            "count" to it.requiredNumber("count").toString(),
                        )
                    }
                "date" ->
                    snapshot.rows("by_date").map {
                        text(
                            "subtotal",
                            "name" to it.string("date").orEmpty(),
                            "total" to money(it.requiredNumber("kopecks")),
                            "count" to it.requiredNumber("count").toString(),
                        )
                    }
                "person" ->
                    snapshot.rows("balances").map {
                        text(
                            "person_total",
                            "name" to people.label(it.requiredNumber("person")),
                            "paid" to money(it.requiredNumber("paid")),
                            "share" to money(it.requiredNumber("share")),
                            "sent" to money(it.requiredNumber("sent")),
                            "received" to money(it.requiredNumber("received")),
                            "balance" to money(it.requiredNumber("balance")),
                        )
                    }
                else -> transferLines(snapshot, people, count > 0)
            }
        val noPurchases = if (count == 0L) listOf(text("no_purchases")) else emptyList()
        return (listOf(header) + noPurchases + lines).joinToString("\n")
    }

    fun deletePreview(
        snapshot: JsonObject,
        count: Long,
    ): String {
        val account = snapshot.obj("account")
        val header =
            text(
                "delete_preview",
                "name" to account.string("name").orEmpty(),
                "state" to text(if (account.string("archived_at") == null) "active" else "archived"),
                "id" to account.requiredNumber("id").toString(),
                "count" to count.toString(),
            )
        val debts =
            if (snapshot.rows("transfers").isEmpty()) {
                listOf(text("delete_no_debt"))
            } else {
                transferLines(snapshot, ExpensePeople(snapshot), hasPurchases = false)
            }
        return (listOf(header) + debts + text("delete_confirm")).joinToString("\n")
    }

    private fun transferLines(
        snapshot: JsonObject,
        people: ExpensePeople,
        hasPurchases: Boolean,
    ): List<String> =
        snapshot
            .rows("transfers")
            .map {
                text(
                    "transfer",
                    "from" to people.label(it.requiredNumber("from")),
                    "to" to people.label(it.requiredNumber("to")),
                    "amount" to money(it.requiredNumber("kopecks")),
                )
            }.ifEmpty {
                val hasRepayments = snapshot.rows("balances").any { (it.number("sent") ?: 0) > 0 }
                if (hasPurchases || hasRepayments) listOf(text("settled")) else emptyList()
            }

    fun entry(
        snapshot: JsonObject,
        row: JsonObject,
        compact: Boolean = false,
    ): String {
        val people = ExpensePeople(snapshot)
        val day = row.string("date").orEmpty()
        val operation =
            when (row.string("kind")) {
                "purchase" -> {
                    val category = snapshot.rows("categories").firstOrNull { it.number("id") == row.number("category") }?.string("name")
                    val shares =
                        row.rows("shares").joinToString(", ") {
                            text(
                                "share",
                                "name" to people.label(it.requiredNumber("person")),
                                "amount" to money(it.requiredNumber("kopecks")),
                            )
                        }
                    text(
                        if (compact) "purchase_compact" else "purchase",
                        "date" to day,
                        "description" to row.string("description").orEmpty(),
                        "total" to money(row.requiredNumber("total")),
                        "payer" to people.label(row.requiredNumber("payer")),
                        "shares" to shares,
                        "category" to (category ?: text("uncategorized")),
                    )
                }
                else ->
                    text(
                        "repayment",
                        "date" to day,
                        "from" to people.label(row.requiredNumber("from")),
                        "to" to people.label(row.requiredNumber("to")),
                        "amount" to money(row.requiredNumber("kopecks")),
                    )
            }
        return if (row.boolean("voided")) text("voided", "entry" to operation) else operation
    }
}

internal fun money(kopecks: Long): String {
    val format = NumberFormat.getNumberInstance(Locale.forLanguageTag("ru-RU"))
    format.maximumFractionDigits = 2
    format.minimumFractionDigits = if (kopecks % KOPECKS_PER_RUBLE == 0L) 0 else 2
    return format.format(BigDecimal.valueOf(kopecks, 2)) + " ₽"
}

internal fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.number(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull

internal fun JsonObject.requiredNumber(key: String): Long = requireNotNull(number(key))

internal fun JsonObject.boolean(key: String): Boolean = (get(key) as? JsonPrimitive)?.booleanOrNull == true

internal fun JsonObject.obj(key: String): JsonObject = get(key) as? JsonObject ?: JsonObject(emptyMap())

internal fun JsonObject.rows(key: String): List<JsonObject> = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

internal fun JsonObject.with(
    key: String,
    value: String?,
) = JsonObject(this + (key to (value?.let(::JsonPrimitive) ?: JsonNull)))

private const val KOPECKS_PER_RUBLE = 100
