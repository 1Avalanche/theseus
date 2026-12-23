package theseus.agent.expense

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import theseus.agent.llm.ToolCall

private const val AMOUNT = """\d+(?:[ \u00a0\u202f]\d{3})*(?:[.,]\d{1,2})?"""
private const val RUBLES = """(?:₽|р\.?|руб(?:\.|ля|лей|ль)?)"""
private val signedAmount = Regex("""(?iuU)(?<![\p{L}\d.,])(?:\bминус\s+|[-−]\s*)($AMOUNT)(?![\d.,])""")
private val spacedSeparator = Regex("""(?iuU)\p{L}(?<!минус)[ \t]+([-–—])[ \t]+($AMOUNT)(?![\d.,])""")
private val amountInText = Regex("""(?U)(?<![\d.,:])($AMOUNT)(?![\d.,:])""")
private val freePurchase = Regex("""(?iuU)\bбесплатно\b""")
private val unitPrice = Regex("""(?iuU)\bпо\s+($AMOUNT)(?![\d.,])(?:\s*$RUBLES)?(\s+(?:с|на)\s+человека\b)?""")
private val paymentWithoutSubject = Regex("""(?U)\s+(?:(?:за|о)?платил[аи]?|отдал[аи]?)\s+$AMOUNT(?:\s*$RUBLES)?""")

/** Уточняем только поля, которые однозначно восстанавливаются из сообщения и справочника счёта. */
internal fun ToolCall.withExpenseTurnFacts(
    text: String,
    mentionedAccount: String?,
    accounts: List<JsonObject>,
): ToolCall {
    val parsed = expenseIntent() ?: return this
    if (parsed.action !in setOf("purchase", "add_person", "create")) return this
    val fallback = mentionedAccount.takeIf { parsed.action == "purchase" }
    val intent = parsed.copy(account = parsed.account ?: fallback)
    val context =
        if (intent.account == null) {
            accounts.singleOrNull()
        } else {
            accounts.singleOrNull {
                it.string("name")?.normalizedExpenseName() == intent.account.normalizedExpenseName()
            }
        }
    val explicitZero = freePurchase.containsMatchIn(text) || amountInText.findAll(text).any { kopecks(it.value) == 0L }
    val priced = intent.purchases.map { it.withMessageAmount(text, explicitZero) }
    val single = priced.singleOrNull()
    val purchase =
        if (intent.action == "purchase" && single != null) {
            val perPerson = single.withPricePerPerson(text)
            listOf(perPerson.withDefaultPeople(text, context).withGroundedDescription(text, intent.account ?: context?.string("name")))
        } else {
            priced
        }
    val updated = intent.copy(purchases = purchase)
    return if (updated == parsed) this else copy(argumentsJson = Json.encodeToString(updated))
}

/** В короткой фразе об оплате все слова могут относиться к счёту, плательщику и сумме. */
private fun PurchaseIntent.withGroundedDescription(
    text: String,
    account: String?,
): PurchaseIntent {
    val label = payer?.normalizedExpenseName()?.takeIf(String::isNotEmpty) ?: return this
    if (description.isNullOrBlank()) return this
    val message = text.normalizedExpenseName().trimEnd('.', '!')
    val prefix =
        account?.let {
            val name = Regex.escape(it.normalizedExpenseName())
            Regex("""(?U)^[«"“]?$name[»"”]?\s*[-–—:]\s*""")
        }
    val payment = prefix?.replaceFirst(message, "") ?: message
    return if (paymentWithoutSubject.matches(payment.removePrefix(label))) copy(description = null) else this
}

private fun PurchaseIntent.withDefaultPeople(
    text: String,
    account: JsonObject?,
): PurchaseIntent {
    val labels = people ?: return this
    if (account == null || except.isNotEmpty() || mentionsSplitRestriction(text)) return this
    val active = (account["people"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull?.normalizedExpenseName() }
    val owner = account.string("owner")?.normalizedExpenseName()
    val selected = labels.map { if (it.isSelf()) owner else it.normalizedExpenseName() }
    val distinct = active.toSet()
    val exact = distinct.isNotEmpty() && selected.size == active.size && distinct.size == active.size && selected.toSet() == distinct
    return if (exact) copy(people = null, all = true) else this
}

private fun PurchaseIntent.withPricePerPerson(text: String): PurchaseIntent {
    val match = unitPrice.findAll(text).singleOrNull() ?: return this
    val (price, explicit) = match.destructured
    return if (perParticipant == true || explicit.isNotEmpty()) copy(amount = price, perParticipant = true) else this
}

private fun PurchaseIntent.withMessageAmount(
    text: String,
    explicitZero: Boolean,
): PurchaseIntent {
    val value = amount?.trim() ?: return this
    if (kopecks(value) == 0L && !explicitZero) return copy(amount = null)
    val unsigned = value.removePrefix("-").trim()
    val positive = kopecks(unsigned)
    return if (value.startsWith("-") && positive != null && priceSeparators(text).any { kopecks(it.groupValues[2]) == positive }) {
        copy(amount = unsigned)
    } else {
        this
    }
}

/** Проверяем исходную реплику, даже если модель уже отбросила знак. */
internal fun ExpenseIntent.requireNonNegativePurchaseAmounts(text: String) {
    for (item in purchases) {
        val value = item.amount ?: continue
        if (value.trimStart().startsWith("-") || value.trimStart().startsWith("−")) clarify("amount")
        val amount = kopecks(value)
        val separators = item.priceSeparators(text).mapNotNull { it.groups[1]?.range?.first }.toSet()
        val negative = signedAmount.findAll(text).any { it.range.first !in separators && kopecks(it.groupValues[1]) == amount }
        if (amount != null && negative) clarify("amount")
    }
}

private fun PurchaseIntent.priceSeparators(text: String): Sequence<MatchResult> {
    val spaced = spacedSeparator.findAll(text)
    val label = description?.takeIf { it.isNotBlank() } ?: return spaced
    val exactLabel = Regex.escape(label)
    val afterLabel = Regex("""(?iuU)(?<![\p{L}])$exactLabel[ \t]+([-–—])[ \t]*($AMOUNT)(?![\d.,])""").findAll(text)
    return spaced + afterLabel
}

private fun kopecks(value: String): Long? = runCatching { expenseKopecks(value, null) }.getOrNull()
