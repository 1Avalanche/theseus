package theseus.agent.expense

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant

private val purchasePair =
    Regex(
        """(?iuU)(?:^|[,.!]\s*)(?:я|он|она)\s+купил[аи]?\s+([\p{L}-]+)\s+и\s+""" +
            """(\d+(?:[ \u00a0\u202f]\d{3})*(?:[.,]\d{1,2})?)\s+отдал[аи]?\s+за\s+([\p{L}-]+)\s*[.!]?\s*$""",
    )

/** В двух покупках одного плательщика сохраняем предмет без суммы, если вторая покупка совпала с разбором. */
internal fun ExpenseIntent.withMissingPurchase(text: String): ExpenseIntent {
    val priced = purchases.singleOrNull()
    val match = purchasePair.find(text)
    if (priced == null || match == null) return this
    val (unpriced, amount, description) = match.destructured
    val samePurchase =
        unpriced.normalizedExpenseName() != description.normalizedExpenseName() &&
            priced.description?.normalizedExpenseName() == description.normalizedExpenseName() &&
            priced.amount?.let { expenseKopecks(it, priced.currency) } == expenseKopecks(amount, null)
    return if (samePurchase) copy(purchases = listOf(PurchaseIntent(description = unpriced, payer = priced.payer), priced)) else this
}

/** До подтверждения новые участники обозначены позициями −1, −2, … в порядке names. */
internal class InitialPurchases(
    val intent: ExpenseIntent,
    val participants: ExpenseParticipants,
    state: JsonObject,
    val source: Instant,
) {
    private val added =
        participants.names.mapIndexed { index, name ->
            buildJsonObject {
                put("id", -1L - index)
                put("name", name)
                put("active", true)
            }
        }
    private val account = state.obj("account")
    private val proposed =
        buildJsonObject {
            val owner = participants.owner?.let { -1L - it } ?: account.number("owner_participant")
            put("account", JsonObject(account + ("owner_participant" to JsonPrimitive(owner))))
            put("people", JsonArray(state.rows("people") + added))
        }

    fun unknownPayer(): String? {
        val people = ExpensePeople(proposed)
        val names = proposed.rows("people").map { it.string("name").orEmpty().normalizedExpenseName() }
        return intent.purchases.mapNotNull { it.payer }.firstOrNull { payer ->
            !payer.isSelf() &&
                payer.normalizedExpenseName() !in names &&
                runCatching { people.id(payer) }.isFailure
        }
    }

    fun purchases(fallback: String): JsonArray {
        val drafts = ExpenseDrafts(proposed, source)
        return JsonArray(
            intent.purchases.map { item ->
                drafts.purchase(item.copy(description = item.description?.takeIf { it.isNotBlank() } ?: fallback))
            },
        )
    }
}
