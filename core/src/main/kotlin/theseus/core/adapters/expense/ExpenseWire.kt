package theseus.core.adapters.expense

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import theseus.core.application.NewExpensePurchase
import theseus.core.application.NewExpenseRepayment
import theseus.core.application.expense.ExpenseFilter
import theseus.core.application.expense.JournalRole
import theseus.core.domain.expense.AmountBasis
import theseus.core.domain.expense.ExpenseAccount
import theseus.core.domain.expense.ExpenseCategory
import theseus.core.domain.expense.ExpenseLedger
import theseus.core.domain.expense.ExpenseParticipant
import theseus.core.domain.expense.ExpensePurchase
import theseus.core.domain.expense.ExpenseRepayment
import theseus.core.domain.expense.PurchaseAmount
import java.time.LocalDate
import java.util.Locale

@Serializable
internal data class ExpenseRequest(
    val action: String,
    val account: Long? = null,
    val version: Long? = null,
    val entry: Long? = null,
    val entries: List<Long> = emptyList(),
    val name: String? = null,
    val names: List<String> = emptyList(),
    @SerialName("owner_position") val ownerPosition: Int? = null,
    @SerialName("include_previous_expenses") val includePreviousExpenses: Boolean? = null,
    val purchases: List<PurchaseInput> = emptyList(),
    @SerialName("initial_purchases") val initialPurchases: List<PurchaseInput> = emptyList(),
    val repayment: RepaymentInput? = null,
    val preview: Boolean = false,
    val force: Boolean = false,
    @SerialName("confirmed_at") val confirmedAt: String? = null,
    val cursor: String? = null,
    val limit: Int = 8,
    val filter: FilterInput = FilterInput(),
    val scope: String? = null,
    val fingerprint: String? = null,
)

@Serializable
internal data class PurchaseInput(
    val date: String,
    val description: String,
    val payer: Long,
    val kopecks: Long,
    @SerialName("per_participant") val perParticipant: Boolean = false,
    val people: List<Long>,
    val category: Long? = null,
) {
    fun draft() =
        NewExpensePurchase(
            LocalDate.parse(date),
            description,
            payer,
            PurchaseAmount(kopecks, if (perParticipant) AmountBasis.PER_PARTICIPANT else AmountBasis.TOTAL),
            people,
            category,
        )
}

@Serializable
internal data class RepaymentInput(
    val date: String,
    val from: Long,
    val to: Long,
    val kopecks: Long,
) {
    fun draft() = NewExpenseRepayment(LocalDate.parse(date), from, to, kopecks)
}

@Serializable
internal data class FilterInput(
    val person: Long? = null,
    val category: Long? = null,
    val uncategorized: Boolean = false,
    val date: String? = null,
    val role: String = "any",
) {
    fun domain() =
        ExpenseFilter(person, category, uncategorized, date?.let(LocalDate::parse), JournalRole.valueOf(role.uppercase(Locale.ROOT)))
}

internal fun <T> Iterable<T>.array(render: (T) -> JsonElement) = JsonArray(map(render))

internal fun ExpenseAccount.json() =
    buildJsonObject {
        put("id", id)
        put("name", name)
        put("timezone", zone.id)
        put("created_at", createdAt.toString())
        put("archived_at", archivedAt?.toString())
        put("version", version)
        put("members_changed_at", membersChangedAt?.toString())
        put("owner_participant", ownerParticipantId)
    }

internal fun ExpenseParticipant.json() =
    buildJsonObject {
        put("id", id)
        put("name", name)
        put("position", position)
        put("active", active)
        newExpensesSince?.let { put("new_expenses_since", it.toString()) }
    }

internal fun ExpenseCategory.json() =
    buildJsonObject {
        put("id", id)
        put("name", name)
    }

internal fun ExpensePurchase.json() =
    buildJsonObject {
        put("id", id)
        put("kind", "purchase")
        put("date", date.toString())
        put("description", description)
        put("payer", payerId)
        put("kopecks", amount.kopecks)
        put("per_participant", amount.basis == AmountBasis.PER_PARTICIPANT)
        put("total", totalKopecks)
        put("category", categoryId)
        put("voided", voided)
        put(
            "shares",
            shares.array {
                buildJsonObject {
                    put("person", it.participantId)
                    put("kopecks", it.kopecks)
                }
            },
        )
    }

internal fun ExpenseRepayment.json() =
    buildJsonObject {
        put("id", id)
        put("kind", "repayment")
        put("date", date.toString())
        put("from", fromId)
        put("to", toId)
        put("kopecks", kopecks)
        put("voided", voided)
    }

internal fun ExpenseLedger.json() =
    buildJsonObject {
        val summary = summarize()
        put("account", account.json())
        put("people", participants.array { it.json() })
        put("categories", categories.array { it.json() })
        put("total", summary.purchases.kopecks)
        put("count", summary.purchases.count)
        put("operation_count", summary.purchases.count + repayments.count { !it.voided })
        put(
            "balances",
            summary.byParticipant.array {
                buildJsonObject {
                    put("person", it.participant.id)
                    put("paid", it.paid)
                    put("share", it.share)
                    put("sent", it.sent)
                    put("received", it.received)
                    put("balance", it.balance)
                }
            },
        )
        put(
            "transfers",
            summary.transfers.array {
                buildJsonObject {
                    put("from", it.fromId)
                    put("to", it.toId)
                    put("kopecks", it.kopecks)
                }
            },
        )
        put(
            "by_category",
            summary.byCategory.array {
                buildJsonObject {
                    put("category", it.category?.json() ?: JsonNull)
                    put("kopecks", it.purchases.kopecks)
                    put("count", it.purchases.count)
                }
            },
        )
        put(
            "by_date",
            summary.byDate.array {
                buildJsonObject {
                    put("date", it.date.toString())
                    put("kopecks", it.purchases.kopecks)
                    put("count", it.purchases.count)
                }
            },
        )
    }
