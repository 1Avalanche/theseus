package theseus.agent.expense

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import theseus.agent.core.CoreUser
import theseus.agent.llm.ToolCall
import theseus.agent.system.AgentStore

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
