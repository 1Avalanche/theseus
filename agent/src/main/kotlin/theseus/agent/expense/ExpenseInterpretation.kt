package theseus.agent.expense

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import theseus.agent.llm.ToolCall

private val opening = Regex("""(?iuU)\b(?:откро(?:й|ем)|открыть|завед(?:и|ём|ем)|завести|созда(?:й|дим|ть)|сдела(?:й|ем|ть))\b""")
private val shortOpening = Regex("""(?iuU)^\s*(?:заведи|создай)\s+(?:нам\s+)?(\p{L}[\p{L} -]*)[.!]?\s*$""")
private val unnamedOpening = Regex("""(?iu)(?:новый\s+)?(?:сч[её]т|общак|складчину|поездку)""")
private val accountWord = Regex("""(?iuU)\b(?:сч[её]т|поездк\p{L}*|общак|складчин\p{L}*)\b""")
private val newGroup = Regex("""(?iuU)\bнов\p{L}*\s+(?:сч[её]т|поездк\p{L}*|общак|складчин\p{L}*)\b""")
private val negative = Regex("""(?iuU)\bне\s+(?:откр|завед|созда|сдела)""")
private val party = Regex("""(?iuU)\b(?:мы с|нас|едут|участники|едем|состав)\b""")
private val selfList = Regex("""(?iuU)(?:^|[,.:—–-]\s*|\bучастники\s+)(?:я\s*(?=,|и\b|\()|мы\s+с\b)""")
private val selfName = Regex("""(?iuU)\bя\s*\(?([\p{L}-]{2,})\)?(?=\s*(?:,|и\b|$))""")
private val reversedSelf = Regex("""(?iuU)\b([\p{L}-]+)\s+это\s+я\b""")
private val paid = Regex("""(?iuU)\b(?:купил\p{L}*|(?:за|о)?платил\p{L}*|отдал\p{L}*)\b""")
private val shorthand = Regex("""(?iuU)\bя\s*[-–—:]?\s*\d+\s+\p{L}""")
private val purchaseEvidence = Regex("""(?iuU)\b\d+(?:[.,]\d+)?\b""")
private val selfPayment =
    Regex("""(?iuU)^\s*(?:ещ[её]\s+)?я\s*(?:\(\s*([\p{L} -]+)\s*\)\s*)?[-–—:]?\s*(\d+(?:[ \u00a0\u202f]\d{3})*(?:[.,]\d{1,2})?)\b""")

internal fun mentionedExpenseAccount(
    text: String,
    accounts: List<JsonObject>,
): String? {
    val input = text.normalizedExpenseName()
    return accounts.mapNotNull { it.string("name") }.singleOrNull { name ->
        val label = Regex.escape(name.normalizedExpenseName())
        Regex("""(?U)\b(?:в\s+(?:сч[её]т\s+)?|(?:в|на)\s+сч[её]т\s+|сч[её]т\s+)[«"“]?$label(?![\p{L}\d-])""").containsMatchIn(input) ||
            Regex("""^(?:[«"“])?$label[»"”]?\s*(?:[:—–]|-(?:\s|$))""").containsMatchIn(input)
    }
}

internal fun requestsAccount(text: String) =
    !negative.containsMatchIn(text) &&
        (
            newGroup.containsMatchIn(text) ||
                shortOpening.matches(text) ||
                opening.containsMatchIn(text) &&
                (accountWord.containsMatchIn(text) || selfList.containsMatchIn(text) || party.containsMatchIn(text))
        )

internal fun ExpenseIntent.describesNewGroup(text: String): Boolean =
    !negative.containsMatchIn(text) &&
        party.containsMatchIn(text) &&
        !purchaseEvidence.containsMatchIn(text) &&
        names.size >= 2 &&
        (name ?: account)?.let { text.contains(it, ignoreCase = true) } == true

internal fun ToolCall.expenseIntent(): ExpenseIntent? {
    if (name != EXPENSE_TOOL) return null
    val intent = runCatching { expenseJson.decodeFromString<ExpenseIntent>(argumentsJson) }.getOrNull() ?: return null
    return intent.copy(account = intent.account?.trim()?.takeIf { it.isNotEmpty() })
}

/** Учитываем только явно указанную принадлежность к группе. Совпадения с именем профиля недостаточно. */
internal fun ExpenseIntent.withSpeaker(
    text: String,
    profile: String?,
): ExpenseIntent {
    val explicit =
        reversedSelf.find(text)?.groupValues?.get(1) ?: selfName
            .find(text)
            ?.groupValues
            ?.get(1)
            ?.takeIf { it.equals(profile, true) || text.contains("($it)", true) || names.any { name -> name.equals(it, true) } }
    val label = explicit ?: profile?.takeIf { selfList.containsMatchIn(text) } ?: return this
    val matches = names.indices.filter { names[it].isSelf() || (names[it].markedOwner() ?: names[it]).equals(label, true) }
    if (matches.size > 1 || (ownerPosition != null && ownerPosition != matches.singleOrNull())) clarify("person")
    val index = matches.singleOrNull()
    return if (index == null) {
        copy(names = listOf(label) + names, ownerPosition = 0)
    } else {
        copy(names = names.mapIndexed { i, name -> if (i == index) label else name }, ownerPosition = index)
    }
}

internal fun ExpenseIntent.withSharedPayer(): ExpenseIntent {
    val first = purchases.firstOrNull()?.payer ?: return this
    if (purchases.mapNotNull { it.payer }.distinct().size > 1) return this
    return copy(purchases = purchases.map { if (it.payer == null) it.copy(payer = first) else it })
}

internal fun ExpenseIntent.incomplete(text: String): Boolean =
    when (action) {
        "create", "add_person" ->
            purchases.isEmpty() &&
                purchaseEvidence.containsMatchIn(text) &&
                (paid.containsMatchIn(text) || shorthand.containsMatchIn(text))
        "purchase", "edit_purchase" -> purchases.isEmpty()
        else -> false
    }

internal fun ExpenseIntent.omittedAccountName(text: String): Boolean {
    val title =
        shortOpening
            .matchEntire(text.substringBefore('.').trim())
            ?.groupValues
            ?.get(1)
            ?.trim()
    return action == "create" && name.isNullOrBlank() && account.isNullOrBlank() && title != null && !unnamedOpening.matches(title)
}

internal fun ToolCall.normalizedExpense(
    text: String,
    profile: String?,
    link: ExpenseLink?,
): String {
    val draft = expenseIntent() ?: clarify("details")
    val updated = if (draft.action == "create") draft.withSpeaker(text, profile) else draft
    updated.requireNonNegativePurchaseAmounts(text)
    if (updated.incomplete(text)) clarify(if (updated.action == "edit_purchase") "edit_changes" else "purchase_details")
    if (updated.needsSplitEvidence(text)) clarify("split")
    val resolved =
        when (updated.action) {
            "purchase" -> updated.withCurrentPayer(text).withMissingPurchase(text).withSharedPayer()
            "add_person", "create" -> updated.withMissingPurchase(text).withSharedPayer()
            "edit_purchase" -> updated.withEditTarget(text, link, misplacedEditNumber())
            else -> updated
        }
    return Json.encodeToString(resolved)
}

private fun ToolCall.misplacedEditNumber(): Long? =
    runCatching {
        Json
            .parseToJsonElement(argumentsJson)
            .jsonObject
            .rows("purchases")
            .singleOrNull()
            ?.number("number")
    }.getOrNull()

/** Восстанавливаем плательщика одиночной покупки только по явной привязке к той же сумме. */
internal fun ExpenseIntent.withCurrentPayer(text: String): ExpenseIntent {
    val item = purchases.singleOrNull() ?: return this
    val match = selfPayment.find(text) ?: return this
    val amount = item.amount ?: return this
    if (item.payer != null && !item.payer.isSelf()) return this
    if (expenseKopecks(match.groupValues[2], null) != expenseKopecks(amount, item.currency)) return this
    val label = match.groupValues[1].trim()
    val draft = copy(purchases = listOf(item.copy(payer = "я")))
    return if (label.isBlank()) draft else draft.withPayerIdentity(label)
}
