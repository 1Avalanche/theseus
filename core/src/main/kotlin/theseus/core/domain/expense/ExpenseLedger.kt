package theseus.core.domain.expense

import java.time.LocalDate

data class ParticipantBalance(
    val participant: ExpenseParticipant,
    val paid: Long = 0,
    val share: Long = 0,
    val sent: Long = 0,
    val received: Long = 0,
) {
    val balance: Long = Math.addExact(paid - share, sent - received)
}

data class ExpenseTransfer(
    val fromId: Long,
    val toId: Long,
    val kopecks: Long,
)

data class PurchaseTotals(
    val kopecks: Long = 0,
    val count: Int = 0,
) {
    internal fun add(kopecks: Long): PurchaseTotals = PurchaseTotals(Math.addExact(this.kopecks, kopecks), Math.incrementExact(count))
}

data class CategoryTotals(
    val category: ExpenseCategory?,
    val purchases: PurchaseTotals,
)

data class DailyTotals(
    val date: LocalDate,
    val purchases: PurchaseTotals,
)

data class ExpenseSummary(
    val purchases: PurchaseTotals,
    val byParticipant: List<ParticipantBalance>,
    val byCategory: List<CategoryTotals>,
    val byDate: List<DailyTotals>,
    val transfers: List<ExpenseTransfer>,
)

/** Полный снимок одного счёта. Выбывшие участники и аннулированные операции остаются в истории. */
data class ExpenseLedger(
    val account: ExpenseAccount,
    val participants: List<ExpenseParticipant>,
    val categories: List<ExpenseCategory> = emptyList(),
    val purchases: List<ExpensePurchase> = emptyList(),
    val repayments: List<ExpenseRepayment> = emptyList(),
) {
    private val categoriesById = categories.associateBy { it.id }

    init {
        val participantIds = participants.map { it.id }.toSet()
        require(participants.size <= MAX_EXPENSE_PARTICIPANTS)
        require(participantIds.size == participants.size)
        require(participants.map { it.position }.distinct().size == participants.size)
        require(account.ownerParticipantId == null || account.ownerParticipantId in participantIds)
        require(categoriesById.size == categories.size)
        require(purchases.map { it.id }.distinct().size == purchases.size)
        require(repayments.map { it.id }.distinct().size == repayments.size)
        require(
            purchases.all { purchase ->
                purchase.payerId in participantIds &&
                    purchase.shares.all { it.participantId in participantIds } &&
                    (purchase.categoryId == null || purchase.categoryId in categoriesById)
            },
        )
        require(repayments.all { it.fromId in participantIds && it.toId in participantIds })
    }

    /** Включает новых участников во все действующие покупки, сохраняя исходные суммы оплаты. */
    fun includeParticipantsInHistory(added: List<ExpenseParticipant>): ExpenseLedger {
        require(added.isNotEmpty())
        val recorded = purchases.filterNot { it.voided }
        require(calculateBalances(recorded).any { it.balance != 0L })
        val people = participants.associateBy { it.id }
        val adjusted =
            purchases.map { purchase ->
                if (purchase.voided) {
                    purchase
                } else {
                    val recipients = purchase.shares.map { people.getValue(it.participantId) } + added
                    val amount = PurchaseAmount(purchase.totalKopecks, AmountBasis.TOTAL)
                    purchase.copy(amount = amount, shares = allocateShares(amount, recipients))
                }
            }
        return copy(participants = participants + added, purchases = adjusted)
    }

    /** Считает четыре сводки по всем записям снимка, включая архивный счёт. */
    fun summarize(): ExpenseSummary {
        val recordedPurchases = purchases.filterNot { it.voided }
        val balances = calculateBalances(recordedPurchases)
        return ExpenseSummary(
            purchases = recordedPurchases.totals(),
            byParticipant = balances,
            byCategory =
                recordedPurchases
                    .groupBy { it.categoryId }
                    .map { (id, entries) -> CategoryTotals(id?.let(categoriesById::getValue), entries.totals()) }
                    .sortedWith(
                        compareByDescending<CategoryTotals> { it.purchases.kopecks }
                            .thenBy(nullsLast()) { it.category?.name }
                            .thenBy(nullsLast()) { it.category?.id },
                    ),
            byDate =
                recordedPurchases
                    .groupBy { it.date }
                    .toSortedMap()
                    .map { (date, entries) -> DailyTotals(date, entries.totals()) },
            transfers = planTransfers(balances),
        )
    }

    private fun calculateBalances(recordedPurchases: List<ExpensePurchase>): List<ParticipantBalance> {
        val totals = participants.sortedBy { it.position }.associateBy({ it.id }, { ParticipantTotals(it) })
        for (purchase in recordedPurchases) {
            val payer = totals.getValue(purchase.payerId)
            payer.paid = Math.addExact(payer.paid, purchase.totalKopecks)
            for (share in purchase.shares) {
                val recipient = totals.getValue(share.participantId)
                recipient.share = Math.addExact(recipient.share, share.kopecks)
            }
        }
        for (repayment in repayments.filterNot { it.voided }) {
            val sender = totals.getValue(repayment.fromId)
            val recipient = totals.getValue(repayment.toId)
            sender.sent = Math.addExact(sender.sent, repayment.kopecks)
            recipient.received = Math.addExact(recipient.received, repayment.kopecks)
        }
        return totals.values.map { ParticipantBalance(it.participant, it.paid, it.share, it.sent, it.received) }
    }

    private class ParticipantTotals(
        val participant: ExpenseParticipant,
    ) {
        var paid: Long = 0
        var share: Long = 0
        var sent: Long = 0
        var received: Long = 0
    }
}

private fun List<ExpensePurchase>.totals(): PurchaseTotals =
    fold(PurchaseTotals()) { totals, purchase -> totals.add(purchase.totalKopecks) }

private class OutstandingBalance(
    val participantId: Long,
    var kopecks: Long,
)

private fun planTransfers(balances: List<ParticipantBalance>): List<ExpenseTransfer> =
    buildList {
        val debtors =
            ArrayDeque(
                balances.filter { it.balance < 0 }.map { OutstandingBalance(it.participant.id, it.balance) },
            )
        val creditors =
            ArrayDeque(
                balances.filter { it.balance > 0 }.map { OutstandingBalance(it.participant.id, it.balance) },
            )
        while (debtors.isNotEmpty() && creditors.isNotEmpty()) {
            val debtor = debtors.first()
            val creditor = creditors.first()
            // Сначала ограничиваем модуль долга остатком кредитора, чтобы не инвертировать Long.MIN_VALUE.
            val amount = -maxOf(debtor.kopecks, -creditor.kopecks)
            add(ExpenseTransfer(debtor.participantId, creditor.participantId, amount))
            debtor.kopecks += amount
            creditor.kopecks -= amount
            if (debtor.kopecks == 0L) debtors.removeFirst()
            if (creditor.kopecks == 0L) creditors.removeFirst()
        }
        check(debtors.isEmpty() && creditors.isEmpty())
    }
