package theseus.core.application.expense

import theseus.core.application.ExpenseRepository
import theseus.core.application.ExpenseRevision
import theseus.core.application.NewExpensePurchase
import theseus.core.application.NewExpenseRepayment
import theseus.core.domain.DomainException
import theseus.core.domain.ErrorCode
import theseus.core.domain.expense.ExpenseLedger
import theseus.core.domain.expense.ExpensePurchase
import theseus.core.domain.expense.ExpenseRepayment
import theseus.core.domain.expense.allocateShares
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.Locale

enum class JournalRole { ANY, PAID, SHARE }

data class ExpenseFilter(
    val participant: Long? = null,
    val category: Long? = null,
    val uncategorized: Boolean = false,
    val date: LocalDate? = null,
    val role: JournalRole = JournalRole.ANY,
)

data class JournalPosition(
    val date: LocalDate,
    val id: Long,
    val kind: String,
)

data class JournalEntry(
    val purchase: ExpensePurchase? = null,
    val repayment: ExpenseRepayment? = null,
) {
    val position: JournalPosition =
        purchase?.let { JournalPosition(it.date, it.id, "purchase") }
            ?: requireNotNull(repayment).let { JournalPosition(it.date, it.id, "repayment") }
}

data class ExpensePage(
    val entries: List<JournalEntry>,
    val next: JournalPosition?,
    val totalKopecks: Long,
)

/** Правила предпросмотра, подтверждения и выборки общих расходов. */
class ExpenseService(
    val repository: ExpenseRepository,
    private val clock: Clock,
) {
    suspend fun find(
        owner: Long,
        account: Long,
    ): ExpenseLedger = repository.find(owner, account) ?: throw DomainException(ErrorCode.NOT_FOUND)

    fun requireConfirmation(at: Instant) {
        val now = clock.instant()
        if (at > now || at.plus(CONFIRMATION_TTL) <= now) throw DomainException(ErrorCode.CONFIRMATION_STALE)
    }

    fun previewPurchase(
        ledger: ExpenseLedger,
        draft: NewExpensePurchase,
    ): ExpensePurchase {
        val people = ledger.participants.associateBy { it.id }
        require(draft.payerId in people && (draft.categoryId == null || ledger.categories.any { it.id == draft.categoryId }))
        val shares = allocateShares(draft.amount, draft.participantIds.map { requireNotNull(people[it]) })
        return ExpensePurchase(0, draft.date, draft.description, draft.payerId, draft.amount, shares, draft.categoryId)
    }

    fun previewRepayment(
        ledger: ExpenseLedger,
        draft: NewExpenseRepayment,
    ): ExpenseRepayment {
        val ids = ledger.participants.map { it.id }.toSet()
        require(draft.fromId in ids && draft.toId in ids)
        return ExpenseRepayment(0, draft.date, draft.fromId, draft.toId, draft.kopecks)
    }

    fun duplicatePurchases(
        ledger: ExpenseLedger,
        purchases: List<ExpensePurchase>,
    ): List<Int> {
        val seen =
            ledger.purchases
                .filterNot { it.voided }
                .map { it.duplicateKey() }
                .toMutableSet()
        return purchases.mapIndexedNotNull { index, purchase -> index.takeUnless { seen.add(purchase.duplicateKey()) } }
    }

    fun duplicateRepayment(
        ledger: ExpenseLedger,
        repayment: ExpenseRepayment,
    ): Boolean =
        ledger.repayments.any {
            !it.voided &&
                it.date == repayment.date &&
                it.kopecks == repayment.kopecks &&
                it.fromId == repayment.fromId &&
                it.toId == repayment.toId
        }

    fun categoryPurchases(
        ledger: ExpenseLedger,
        ids: List<Long>,
        names: List<String>,
    ): List<ExpensePurchase> {
        val active = ledger.purchases.filterNot { it.voided }
        if (ids.isNotEmpty()) {
            val matches = active.filter { it.id in ids }
            if (matches.size != ids.size) throw DomainException(ErrorCode.NOT_FOUND)
            return matches
        }
        require(names.isNotEmpty() && names.none { it.isBlank() })
        val matches = names.map { name -> active.filter { normalized(it.description).contains(normalized(name)) } }
        if (matches.any { it.isEmpty() }) throw DomainException(ErrorCode.NOT_FOUND)
        return matches.flatten().distinctBy { it.id }
    }

    fun journal(
        ledger: ExpenseLedger,
        filter: ExpenseFilter,
        before: JournalPosition?,
        limit: Int,
    ): ExpensePage {
        require(limit in 1..MAX_PAGE)
        require(!(filter.category != null && filter.uncategorized))
        require(filter.category == null || ledger.categories.any { it.id == filter.category })
        require(filter.participant == null || ledger.participants.any { it.id == filter.participant })
        val matchingPurchases = ledger.purchases.filter { it.matches(filter) }
        val entries =
            (
                matchingPurchases.map { JournalEntry(purchase = it) } +
                    ledger.repayments.filter { it.matches(filter) }.map { JournalEntry(repayment = it) }
            ).sortedWith { first, second -> journalOrder.compare(first.position, second.position) }
        val candidates =
            entries
                .asSequence()
                .filter { before == null || journalOrder.compare(it.position, before) > 0 }
                .take(limit + 1)
                .toList()
        return ExpensePage(
            candidates.take(limit),
            candidates.getOrNull(limit)?.let { candidates[limit - 1].position },
            matchingPurchases.filterNot { it.voided }.fold(0L) { total, purchase ->
                val value =
                    if (filter.role == JournalRole.SHARE && filter.participant != null) {
                        purchase.shares.first { it.participantId == filter.participant }.kopecks
                    } else {
                        purchase.totalKopecks
                    }
                Math.addExact(total, value)
            },
        )
    }

    suspend fun applyPurchases(
        owner: Long,
        revision: ExpenseRevision,
        drafts: List<NewExpensePurchase>,
        force: Boolean,
    ): List<ExpensePurchase> {
        val ledger = find(owner, revision.accountId)
        ledger.requireRevision(revision)
        val duplicates = duplicatePurchases(ledger, drafts.map { previewPurchase(ledger, it) })
        if (!force && duplicates.isNotEmpty()) throw DomainException(ErrorCode.CONFIRMATION_REQUIRED)
        return repository.addPurchases(owner, revision, drafts)
    }

    suspend fun applyRepayment(
        owner: Long,
        revision: ExpenseRevision,
        draft: NewExpenseRepayment,
        force: Boolean,
    ): ExpenseRepayment {
        val ledger = find(owner, revision.accountId)
        ledger.requireRevision(revision)
        if (!force && duplicateRepayment(ledger, previewRepayment(ledger, draft))) throw DomainException(ErrorCode.CONFIRMATION_REQUIRED)
        return repository.addRepayment(owner, revision, draft)
    }

    companion object {
        private val CONFIRMATION_TTL = Duration.ofHours(1)
        const val MAX_PAGE = 30
    }
}

private val journalOrder = compareByDescending<JournalPosition> { it.date }.thenByDescending { it.id }.thenBy { it.kind }
private val spaces = Regex("\\s+")

private fun normalized(text: String) =
    text
        .trim()
        .lowercase(Locale.ROOT)
        .replace('ё', 'е')
        .replace(spaces, " ")

private fun ExpensePurchase.duplicateKey() =
    listOf(
        date,
        payerId,
        normalized(description),
        totalKopecks,
        shares.toSet(),
    )

private fun ExpenseLedger.requireRevision(revision: ExpenseRevision) {
    if (account.version != revision.version) throw DomainException(ErrorCode.CONFIRMATION_STALE)
}

private fun ExpensePurchase.matches(filter: ExpenseFilter): Boolean =
    (filter.date == null || date == filter.date) &&
        (filter.category == null || categoryId == filter.category) &&
        (!filter.uncategorized || categoryId == null) &&
        (
            filter.participant == null ||
                when (filter.role) {
                    JournalRole.ANY -> payerId == filter.participant || shares.any { it.participantId == filter.participant }
                    JournalRole.PAID -> payerId == filter.participant
                    JournalRole.SHARE -> shares.any { it.participantId == filter.participant }
                }
        )

private fun ExpenseRepayment.matches(filter: ExpenseFilter): Boolean =
    (filter.date == null || date == filter.date) &&
        filter.category == null &&
        !filter.uncategorized &&
        filter.role == JournalRole.ANY &&
        (filter.participant == null || filter.participant == fromId || filter.participant == toId)
