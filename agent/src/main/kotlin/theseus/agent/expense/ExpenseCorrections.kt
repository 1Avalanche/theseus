package theseus.agent.expense

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import theseus.agent.core.CoreUser
import theseus.agent.llm.ToolCall
import theseus.agent.system.AgentStore

private const val RUBLES = """(?:\s*(?:₽|р\.?|руб(?:\.|ля|лей|ль)?))?"""
private const val SUM = """\d+(?:[ \u00a0\u202f]\d{3})*(?:[.,]\d{1,2})?"""
private const val CHANGE = """(?:измени|исправь|поправь)"""
private const val CHANGE_PREFIX = """(?:$CHANGE\s*[:,]?\s*)?"""
private const val AMOUNT_CUE = """(?:сумм[ау]\s+(?:должна\s+быть\s+|на\s+)?|должно\s+быть\s+|на\s+)"""
private const val NUMBER = """(?:№\s*)?([1-9]\d{0,8})"""
private const val ENTRY = """(операци[юя]|покупк[уя]|запис[ьи]|возврат|пункт)"""
private val numberedAmountChange =
    Regex("""(?iuU)^\s*$CHANGE\s+(?:$NUMBER\s*$ENTRY|$ENTRY\s+$NUMBER)\s*[:\-–—,]?\s*(.+)$""")
private val oldAmountFirst =
    Regex(
        """(?iuU)^\s*$CHANGE_PREFIX(?:должно\s+быть\s+)?не\s+(?<previous>$SUM)$RUBLES""" +
            """\s*,?\s*а\s+(?<amount>$SUM)$RUBLES[.!]?\s*$""",
    )
private val newAmountFirst =
    Regex(
        """(?iuU)^\s*$CHANGE_PREFIX(?:$AMOUNT_CUE)?(?<amount>$SUM)$RUBLES""" +
            """(?:\s*,\s*|\s+)(?:(?:а\s+)?не|вместо)\s+(?<previous>$SUM)$RUBLES[.!]?\s*$""",
    )
private val setAmount =
    Regex("""(?iuU)^\s*$CHANGE_PREFIX$AMOUNT_CUE($SUM)$RUBLES[.!]?\s*$""")

internal data class ExpenseAmountChange(
    val number: Int?,
    val kind: String?,
    val previous: String?,
    val amount: String,
) {
    fun target(link: ExpenseLink): EntryLink? {
        val entry =
            when {
                number == null -> link.entries.singleOrNull()
                link.view == "journal" || link.view == "report" && link.entries.any { it.description != null } ->
                    link.entries.getOrNull(number - 1)
                else -> null
            }
        return entry?.takeIf { kind == null || it.kind == kind }
    }

    companion object {
        fun parse(text: String): ExpenseAmountChange? {
            val numbered = numberedAmountChange.matchEntire(text)
            val number = (numbered?.groups?.get(1) ?: numbered?.groups?.get(4))?.value?.toInt()
            val kind =
                when ((numbered?.groups?.get(2) ?: numbered?.groups?.get(3))?.value?.lowercase(java.util.Locale.ROOT)) {
                    "покупку", "покупка" -> "purchase"
                    "возврат" -> "repayment"
                    else -> null
                }
            val tail = numbered?.groups?.get(5)?.value ?: text
            val replacement = oldAmountFirst.matchEntire(tail) ?: newAmountFirst.matchEntire(tail)
            val amount = replacement?.groups?.get("amount")?.value ?: setAmount.matchEntire(tail)?.groupValues?.get(1) ?: return null
            return ExpenseAmountChange(number, kind, replacement?.groups?.get("previous")?.value, amount)
        }
    }
}

/** Для текстовой правки ищем название только среди строк доставленного отчёта. */
internal fun ExpenseIntent.withEditTarget(
    text: String,
    link: ExpenseLink?,
    nestedNumber: Long?,
): ExpenseIntent {
    val patch = purchases.singleOrNull() ?: return this
    if (link?.account == null || patch.amount == null) return this
    val input = text.normalizedExpenseName()
    val mentioned =
        link.entries.mapIndexedNotNull { index, row ->
            val label = row.description?.normalizedExpenseName()?.takeIf { it.isNotEmpty() } ?: return@mapIndexedNotNull null
            val match = Regex("""(?U)(?<![\p{L}\d])${Regex.escape(label)}(?![\p{L}\d])""")
            (index + 1).takeIf { row.kind == "purchase" && match.containsMatchIn(input) }
        }
    val unique = mentioned.singleOrNull() ?: return this
    if (listOfNotNull(number?.toLong(), nestedNumber).any { it != unique.toLong() }) clarify("entry")
    val label = link.entries[unique - 1].description
    if (patch.description != null && patch.description.normalizedExpenseName() != label?.normalizedExpenseName()) return this
    return copy(number = unique, purchases = listOf(patch.copy(description = null)))
}

/** Убираем повтор только при точном совпадении с сохранённой суммой той же записи. */
internal suspend fun currentCorrection(
    calls: List<ToolCall>,
    link: ExpenseLink?,
    text: String,
    load: suspend (Long, Long) -> JsonObject,
): List<ToolCall> {
    val account = link?.account ?: return calls
    if (calls.size != 2 || link.view != "report") return calls
    val edits = calls.map { it.amountEdit(link) ?: return calls }
    val current = edits.singleOrNull { it.matches(text) } ?: return calls
    val prior = edits.single { it !== current }
    if (prior.entry.id == current.entry.id || prior.mentioned(text)) return calls
    val saved = load(account, prior.entry.id)
    val unchanged =
        !saved.boolean("voided") &&
            saved.number("total") == prior.amount &&
            saved.string("description") == prior.entry.description
    return if (unchanged) listOf(current.call) else calls
}

private data class AmountEdit(
    val call: ToolCall,
    val entry: EntryLink,
    val amount: Long,
) {
    fun mentioned(text: String) = text.contains(requireNotNull(entry.description), ignoreCase = true)

    fun matches(text: String) =
        mentioned(text) &&
            Regex("""\d+(?:[ \u00a0\u202f]\d{3})*(?:[.,]\d{1,2})?""")
                .findAll(text)
                .any { runCatching { expenseKopecks(it.value, null) }.getOrNull() == amount }
}

private fun ToolCall.amountEdit(link: ExpenseLink): AmountEdit? {
    val intent = expenseIntent() ?: return null
    val row = link.entries.getOrNull((intent.number ?: 0) - 1) ?: return null
    val item = intent.purchases.singleOrNull() ?: return null
    if (intent.action != "edit_purchase" || row.kind != "purchase" || row.description.isNullOrBlank()) return null
    if (item.description != null && item.description != row.description) return null
    if (item != PurchaseIntent(description = item.description, amount = item.amount, currency = item.currency)) return null
    val amount = runCatching { expenseKopecks(requireNotNull(item.amount), item.currency) }.getOrNull() ?: return null
    return AmountEdit(this, row, amount)
}

internal suspend fun AgentStore.completedExpense(
    user: CoreUser,
    callback: String,
): JsonObject? {
    val event = "expense:${callback.removePrefix("ex:y:")}"
    val (operation, result) =
        eventOperations(event).singleOrNull {
            it.first.eventKey == "$event:apply" && it.first.userId == user.id && it.second?.status == io.ktor.http.HttpStatusCode.OK.value
        } ?: return null
    val account = result?.body?.obj("account")?.string("name") ?: return null
    val body = operation.body
    return buildJsonObject {
        put("account", account)
        put("action", body.string("action"))
        val purchases = body.rows("purchases") + body.rows("initial_purchases")
        put(
            "purchases",
            kotlinx.serialization.json.JsonArray(
                purchases.map { row ->
                    buildJsonObject {
                        put("description", row.string("description"))
                        put("kopecks", row.number("kopecks"))
                    }
                },
            ),
        )
        body.obj("repayment").number("kopecks")?.let { put("repaid_kopecks", it) }
    }
}
