package theseus.agent.expense

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

private val ownerSuffix = Regex("""(?iu)(.+?)\s*\(\s*я\s*\)""")
private val ownerPrefix = Regex("""(?iu)я\s*\(\s*([^()]+?)\s*\)""")
private val pronouns = setOf("я", "меня", "мне", "мной", "мною")

@Serializable
internal data class PendingParticipantAddition(
    val request: JsonObject,
    val prompt: String,
)

internal enum class ExpenseHistoryPolicy(
    val textKey: String,
    val includePreviousExpenses: Boolean,
) {
    FUTURE("future", false),
    FROM_START("from_start", true),
    ;

    companion object {
        fun parse(answer: String): ExpenseHistoryPolicy? =
            when (answer.normalizedExpenseName().trimEnd('.', '!')) {
                "только новые",
                "с момента добавления",
                "только с момента добавления",
                "с момента его добавления",
                "с этого момента",
                -> FUTURE
                "с начала счета", "с самого начала", "с начала", "все расходы", "с самого начала создания счета" -> FROM_START
                else -> null
            }
    }
}

/** Распознаёт также старые записи, где пометка ведущего стала частью имени. */
internal fun String.markedOwner(): String? =
    (ownerSuffix.matchEntire(trim()) ?: ownerPrefix.matchEntire(trim()))?.groupValues?.get(1)?.trim()

internal fun String.isSelf() = normalizedExpenseName() in pronouns

internal class ExpenseParticipants(
    intent: ExpenseIntent,
    profileName: String?,
) {
    private val raw =
        intent.names.ifEmpty {
            if (intent.action ==
                "add_person"
            ) {
                listOfNotNull(intent.name ?: intent.person)
            } else {
                intent.purchases
                    .flatMap { listOfNotNull(it.payer) + it.people.orEmpty() }
                    .distinctBy { it.normalizedExpenseName() }
            }
        }
    private val marked = raw.indices.filter { raw[it].isSelf() || raw[it].markedOwner() != null }
    val owner = marked.singleOrNull() ?: intent.ownerPosition
    val names = raw.map { it.markedOwner() ?: if (it.isSelf()) profileName ?: clarify("person") else it.trim() }

    init {
        if (marked.size > 1 || (owner != null && owner !in raw.indices)) clarify("person")
        if (names.any { it.isBlank() }) clarify("person")
        if (names.isEmpty() && intent.action == "add_person") clarify("person")
    }

    fun writeTo(body: JsonObjectBuilder) {
        body.put("names", JsonArray(names.map(::JsonPrimitive)))
        body.put("owner_position", owner)
    }

    fun display() = names.mapIndexed { index, name -> if (index == owner) "$name (я)" else name }.joinToString(", ")
}

/** Привязка ответа действует только для данного черновика, без скрытой записи в счёт. */
internal fun ExpenseIntent.withPayerIdentity(label: String): ExpenseIntent {
    fun resolve(value: String?) = if (value?.isSelf() == true) label else value
    return copy(
        purchases =
            purchases.map { item ->
                item.copy(
                    payer = resolve(item.payer),
                    people = item.people?.map { requireNotNull(resolve(it)) },
                    except = item.except.map { requireNotNull(resolve(it)) },
                )
            },
        repayment = repayment?.copy(from = resolve(repayment.from), to = resolve(repayment.to)),
    )
}

internal fun ExpenseIntent.nextMissingAmount(): PurchaseIntent? =
    purchases.firstOrNull { action in setOf("purchase", "create", "add_person") && it.amount.isNullOrBlank() }

internal fun ExpenseIntent.withNextAmount(answer: String): ExpenseIntent {
    val index = purchases.indexOf(requireNotNull(nextMissingAmount()))
    return copy(purchases = purchases.mapIndexed { i, item -> if (i == index) item.copy(amount = answer) else item })
}
