@file:Suppress("TooManyFunctions") // Форматирование финансовых полей и доступ к снимку core.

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
import java.math.BigInteger
import java.text.NumberFormat
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@Suppress("TooManyFunctions") // Общие шаблоны и форматирование экранов счёта.
internal class ExpenseRender(
    private val texts: Texts,
    private val clock: Clock,
) {
    fun text(
        key: String,
        vararg fields: Pair<String, String>,
    ): String = texts.get(key, fields.toMap())

    fun html(
        key: String,
        vararg fields: Pair<String, String>,
    ): String = text(key, *fields.map { (name, value) -> name to escapeExpenseHtml(value) }.toTypedArray())

    fun heading(
        snapshot: JsonObject,
        section: String,
    ): String = html("heading", "name" to snapshot.obj("account").string("name").orEmpty(), "section" to text(section))

    fun accountLabel(account: JsonObject): String =
        text(
            "account_line",
            "name" to account.string("name").orEmpty(),
            "date" to
                account
                    .string("created_at")
                    ?.let { formatDate(Instant.parse(it).atZone(zone(account)).toLocalDate(), account) }
                    .orEmpty(),
            "state" to text(if (account.string("archived_at") == null) "active" else "archived"),
        )

    fun date(
        value: String?,
        account: JsonObject,
    ): String = value?.let { formatDate(LocalDate.parse(it), account) }.orEmpty()

    private fun formatDate(
        date: LocalDate,
        account: JsonObject,
    ): String {
        val currentYear = clock.instant().atZone(zone(account)).year
        return date.format(if (date.year == currentYear) currentYearFormat else otherYearFormat)
    }

    private fun zone(account: JsonObject): ZoneId = account.string("timezone")?.let(ZoneId::of) ?: clock.zone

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
                    escapeExpenseHtml(label)
                }
            return listOf("<b>" + text(key) + "</b>\n" + entries.ifEmpty { listOf(text("group_empty_section")) }.joinToString("\n"))
        }
        return listOf("<b>" + text("group_title.$scope") + "</b>") +
            (if (scope == "all") section("group_active", true) else emptyList()) +
            section("group_archive", false) + listOf(text("group_warning.$scope"))
    }

    fun summary(
        snapshot: JsonObject,
        view: String,
    ): List<String> {
        val final = view == "final"
        val people = snapshot.rows("people")
        val purchases = snapshot.requiredNumber("count")
        val count = snapshot.number("operation_count") ?: purchases
        val header =
            html(
                "summary",
                "total" to money(snapshot.requiredNumber("total")),
                "count" to quantity("operations", count),
                "people" to quantity("participants", people.size.toLong()),
            )
        val title =
            if (final) {
                heading(snapshot, "button.final")
            } else {
                html("account_heading", "name" to snapshot.obj("account").string("name").orEmpty()) +
                    if (snapshot.obj("account").string("archived_at") == null) "" else "\n<i>" + text("archived") + "</i>"
            }
        val details =
            if (final) {
                transferLines(snapshot).ifEmpty {
                    if (count == 0L && snapshot.rows("balances").none { (it.number("sent") ?: 0) > 0 }) {
                        listOf(text("no_purchases"))
                    } else {
                        listOf(text("settled"))
                    }
                }
            } else {
                val labels = ExpensePeople(snapshot)
                val names =
                    people.joinToString(", ") { person ->
                        val name = labels.label(person.requiredNumber("id"))
                        val since = person.string("new_expenses_since")?.let { LocalDate.parse(it).format(shortDateFormat) }
                        if (since == null) name else text("summary_participant_since", "name" to name, "date" to since)
                    }
                listOfNotNull(escapeExpenseHtml(names).takeIf(String::isNotBlank), text("no_purchases").takeIf { purchases == 0L })
            }
        return listOf(title, header) + details
    }

    private fun quantity(
        key: String,
        count: Long,
    ): String {
        val form =
            when {
                count % 100 in 11..14 -> "many"
                count % 10 == 1L -> "one"
                count % 10 in 2..4 -> "few"
                else -> "many"
            }
        return text("count.$key.$form", "count" to count.toString())
    }

    fun deletePreview(
        snapshot: JsonObject,
        count: Long,
    ): List<String> {
        val account = snapshot.obj("account")
        val header =
            html(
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
                transferLines(snapshot)
            }
        return listOf(header) + debts + text("delete_confirm")
    }

    private fun transferLines(snapshot: JsonObject): List<String> {
        val transfers = snapshot.rows("transfers")
        if (transfers.isEmpty()) return emptyList()
        val people = ExpensePeople(snapshot)
        val lines =
            transfers.map {
                html(
                    "transfer",
                    "from" to people.label(it.requiredNumber("from")),
                    "to" to people.label(it.requiredNumber("to")),
                    "amount" to money(it.requiredNumber("kopecks")),
                )
            }
        val footer =
            html(
                "transfer_total",
                "count" to quantity("transfers", transfers.size.toLong()),
                "total" to money(transfers.fold(BigInteger.ZERO) { sum, row -> sum + row.requiredNumber("kopecks").toBigInteger() }),
            )
        return listOf(html("transfer_heading") + "\n\n" + lines.first()) + lines.drop(1) + footer
    }

    fun entry(
        snapshot: JsonObject,
        row: JsonObject,
        number: Int? = null,
        showDate: Boolean = false,
        draft: Boolean = false,
    ): String {
        val people = ExpensePeople(snapshot)
        val prefix = number?.let { "$it. " }.orEmpty()
        val operation =
            when (row.string("kind")) {
                "purchase" -> {
                    val title =
                        html(
                            if (draft) "purchase_draft" else "purchase",
                            "description" to (prefix + row.string("description").orEmpty()),
                            "total" to money(row.requiredNumber("total")),
                        )
                    val payer = html("payer", "name" to people.label(row.requiredNumber("payer")))
                    val split = distribution(row, people, draft)
                    listOfNotNull(title, if (draft) "\n$payer" else "<i>$payer</i>", split).joinToString("\n")
                }
                else ->
                    html(
                        "repayment",
                        "prefix" to prefix,
                        "from" to people.label(row.requiredNumber("from")),
                        "to" to people.label(row.requiredNumber("to")),
                        "amount" to money(row.requiredNumber("kopecks")),
                    )
            }
        val dated =
            if (showDate) {
                "<i>" + escapeExpenseHtml(date(row.string("date"), snapshot.obj("account"))) + "</i>\n" + operation
            } else {
                operation
            }
        return if (row.boolean("voided")) "<s>$dated</s>\n<i>" + text("voided") + "</i>" else dated
    }

    fun distribution(
        row: JsonObject,
        people: ExpensePeople,
        draft: Boolean,
    ): String? {
        val shares = row.shareAmounts()
        if (shares.isEmpty()) return null
        val all = shares.keys == people.active().toSet()
        val equal = shares.values.distinct().singleOrNull()
        val defaultRounded = shares.values.max() - shares.values.min() <= 1
        val names = shares.keys.joinToString(", ", transform = people::label)
        return when {
            draft && all && defaultRounded -> null
            draft && defaultRounded -> html("draft_beneficiaries", "names" to names)
            equal != null -> html("equal_shares", "names" to if (all) text("report_all") else names, "amount" to money(equal))
            else ->
                shares.entries.joinToString("\n") { (person, amount) ->
                    html("share", "name" to people.label(person), "amount" to money(amount))
                }
        }
    }
}

private val russian = Locale.forLanguageTag("ru-RU")
private val currentYearFormat = DateTimeFormatter.ofPattern("d MMMM, EEEE", russian)
private val otherYearFormat = DateTimeFormatter.ofPattern("d MMMM uuuu, EEEE", russian)
private val shortDateFormat = DateTimeFormatter.ofPattern("dd.MM.uu")

internal fun JsonObject.shareAmounts(): Map<Long, Long> =
    rows("shares").associate { it.requiredNumber("person") to it.requiredNumber("kopecks") }

internal fun money(kopecks: Long): String = money(kopecks.toBigInteger())

internal fun money(kopecks: BigInteger): String {
    val amount = BigDecimal(kopecks, 2)
    val format = NumberFormat.getNumberInstance(Locale.forLanguageTag("ru-RU"))
    format.maximumFractionDigits = 2
    format.minimumFractionDigits = if (amount.stripTrailingZeros().scale() <= 0) 0 else 2
    return format.format(amount).replace('-', '−') + " ₽"
}

internal fun signedMoney(kopecks: Long): String = (if (kopecks > 0) "+" else "") + money(kopecks)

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
