package theseus.core.domain.expense

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class ExpenseLedgerTest {
    private val firstDay = LocalDate.of(2026, 7, 12)
    private val secondDay = firstDay.plusDays(1)
    private val createdAt = Instant.parse("2026-07-12T10:00:00Z")
    private val masha = ExpenseParticipant(20, "Маша", 0)
    private val anya = ExpenseParticipant(10, "Аня", 1)
    private val sasha = ExpenseParticipant(30, "Саша", 2)
    private val participants = listOf(sasha, anya, masha)
    private val account = ExpenseAccount(1, 2, "Дача", ZoneId.of("Asia/Yekaterinburg"), createdAt, masha.id)
    private val emptyLedger = ExpenseLedger(account, participants)
    private val transport = ExpenseCategory(1, "Транспорт")
    private val food = ExpenseCategory(2, "Еда")
    private val leisure = ExpenseCategory(3, "Отдых")

    @Test
    fun `summarizes the dacha purchases in four views`() {
        val summary = dacha().summarize()

        assertEquals(PurchaseTotals(650_000, 4), summary.purchases)
        assertEquals(
            listOf(
                ParticipantBalance(masha, paid = 250_000, share = 233_334),
                ParticipantBalance(anya, paid = 300_000, share = 233_334),
                ParticipantBalance(sasha, paid = 100_000, share = 183_332),
            ),
            summary.byParticipant,
        )
        assertEquals(
            listOf(
                CategoryTotals(food, PurchaseTotals(300_000, 1)),
                CategoryTotals(transport, PurchaseTotals(250_000, 2)),
                CategoryTotals(leisure, PurchaseTotals(100_000, 1)),
            ),
            summary.byCategory,
        )
        assertEquals(
            listOf(DailyTotals(firstDay, PurchaseTotals(500_000, 2)), DailyTotals(secondDay, PurchaseTotals(150_000, 2))),
            summary.byDate,
        )
        assertEquals(listOf(ExpenseTransfer(sasha.id, masha.id, 16_666), ExpenseTransfer(sasha.id, anya.id, 66_666)), summary.transfers)
        assertEquals(0L, summary.byParticipant.sumOf { it.balance })
    }

    @Test
    fun `recalculates balances after repayments and correcting a per participant purchase`() {
        val original = dacha()
        val repayment = ExpenseRepayment(1, secondDay, sasha.id, masha.id, 10_000)
        val withRepayment = original.copy(repayments = listOf(repayment))
        assertEquals(original.summarize().purchases, withRepayment.summarize().purchases)
        assertEquals(listOf(6_666L, 66_666L), withRepayment.summarize().transfers.map { it.kopecks })

        val correctedRepayment = withRepayment.copy(repayments = listOf(repayment.copy(kopecks = 15_000)))
        assertEquals(listOf(1_666L, 66_666L), correctedRepayment.summarize().transfers.map { it.kopecks })

        val beach = original.purchases.last()
        val amount = PurchaseAmount(40_000, AmountBasis.PER_PARTICIPANT)
        val correctedBeach = beach.copy(amount = amount, shares = allocateShares(amount, listOf(masha, anya)))
        val corrected = correctedRepayment.copy(purchases = original.purchases.dropLast(1) + correctedBeach)
        val archived = corrected.copy(account = corrected.account.archive(createdAt.plusSeconds(60)))

        assertEquals(PurchaseTotals(630_000, 4), archived.summarize().purchases)
        assertEquals(listOf(11_666L, 76_666L, -88_332L), archived.summarize().byParticipant.map { it.balance })
        assertEquals(corrected.summarize(), archived.summarize())
        assertFalse(archived.account.isActive)
        assertEquals(1L, archived.account.version)
        assertThrows<IllegalStateException> { archived.account.archive(createdAt.plusSeconds(60)) }
        assertThrows<IllegalArgumentException> { archived.account.reopen(3) }
        val reopened = archived.account.reopen(2)
        assertTrue(reopened.isActive)
        assertEquals(account.copy(version = 2), reopened)
    }

    @Test
    fun `allows a payer outside shares and counts a purchase for oneself`() {
        val forAnya = purchase(1, 30_000, masha, listOf(anya))
        val forMasha = purchase(2, 10_000, masha, listOf(masha))
        val summary =
            emptyLedger
                .copy(
                    purchases = listOf(forAnya, forMasha),
                    participants = listOf(masha, anya.copy(active = false), sasha),
                ).summarize()

        assertEquals(PurchaseTotals(40_000, 2), summary.purchases)
        assertEquals(listOf(30_000L, -30_000L, 0L), summary.byParticipant.map { it.balance })
        assertEquals(listOf(ExpenseTransfer(anya.id, masha.id, 30_000)), summary.transfers)
    }

    @Test
    fun `accepts overpayment then ignores voided entries without removing them`() {
        val purchase = purchase(1, 48_000, masha, listOf(anya))
        val repayment = ExpenseRepayment(1, firstDay, anya.id, masha.id, 50_000)
        val ledger = emptyLedger.copy(purchases = listOf(purchase), repayments = listOf(repayment))

        assertEquals(listOf(ExpenseTransfer(masha.id, anya.id, 2_000)), ledger.summarize().transfers)
        assertEquals(PurchaseTotals(48_000, 1), ledger.summarize().purchases)
        val withoutRepayment = ledger.copy(repayments = listOf(repayment.copy(voided = true)))
        assertEquals(listOf(ExpenseTransfer(anya.id, masha.id, 48_000)), withoutRepayment.summarize().transfers)

        val voided = withoutRepayment.copy(purchases = listOf(purchase.copy(voided = true)))
        assertEquals(emptyLedger.summarize(), voided.summarize())
        assertTrue(voided.purchases.single().voided)
        assertTrue(voided.repayments.single().voided)
    }

    @Test
    fun `new participants share each historical purchase without increasing its paid amount`() {
        val newcomer = ExpenseParticipant(99, "Лена", 3)
        val repayment = ExpenseRepayment(1, firstDay, sasha.id, masha.id, 10_000)
        val cancelled = purchase(5, 1_000, masha, listOf(masha)).copy(voided = true)
        val original = dacha().let { it.copy(purchases = it.purchases + cancelled, repayments = listOf(repayment)) }
        val updated = original.includeParticipantsInHistory(listOf(newcomer))
        val beach = updated.purchases.single { it.id == 4L }
        assertEquals(
            listOf(ExpenseShare(masha.id, 33_334), ExpenseShare(anya.id, 33_333), ExpenseShare(newcomer.id, 33_333)),
            beach.shares,
        )
        assertEquals(PurchaseAmount(100_000, AmountBasis.TOTAL), beach.amount)
        assertEquals(original.purchases.map { it.payerId }, updated.purchases.map { it.payerId })
        assertEquals(original.purchases.map { it.totalKopecks }, updated.purchases.map { it.totalKopecks })
        assertEquals(listOf(repayment), updated.repayments)
        assertEquals(cancelled, updated.purchases.last())
        assertTrue(updated.purchases.filterNot { it.voided }.all { row -> row.shares.any { it.participantId == newcomer.id } })
    }

    @Test
    fun `rejects retroactive distribution when all balances are settled`() {
        val paid = purchase(1, 200, masha, listOf(masha, anya))
        val settled = ExpenseRepayment(1, firstDay, anya.id, masha.id, 100)
        val ledger = emptyLedger.copy(purchases = listOf(paid), repayments = listOf(settled))
        assertThrows<IllegalArgumentException> { ledger.includeParticipantsInHistory(listOf(ExpenseParticipant(99, "Лена", 3))) }
    }

    @Test
    fun `sorts equal categories by name and id and moves a backdated purchase between days`() {
        val otherFood = food.copy(id = 9)
        val entries =
            listOf(
                purchase(1, 100, masha, listOf(masha), secondDay, transport),
                purchase(2, 100, masha, listOf(masha), firstDay, otherFood),
                purchase(3, 100, masha, listOf(masha), secondDay, food),
                purchase(4, 100, masha, listOf(masha)),
            )
        val ledger = emptyLedger.copy(categories = listOf(transport, otherFood, food), purchases = entries)
        val summary = ledger.summarize()
        assertEquals(listOf(food, otherFood, transport, null), summary.byCategory.map { it.category })
        assertEquals(listOf(PurchaseTotals(200, 2), PurchaseTotals(200, 2)), summary.byDate.map { it.purchases })
        val moved = ledger.copy(purchases = listOf(entries[0].copy(date = firstDay)) + entries.drop(1)).summarize()
        assertEquals(listOf(DailyTotals(firstDay, PurchaseTotals(300, 3)), DailyTotals(secondDay, PurchaseTotals(100, 1))), moved.byDate)
        assertEquals(summary.purchases, moved.purchases)
        assertEquals(emptyList<ExpenseTransfer>(), moved.transfers)
    }

    @Test
    fun `settles several debtors and creditors in join order within the transfer bound`() {
        val people = (1..30).map { ExpenseParticipant(it.toLong(), "Участник $it", it) }
        val creditors = people.take(15)
        val debtors = people.drop(15)
        val debt = purchase(1, 29, creditors.first(), debtors)
        val repayments = creditors.drop(1).map { ExpenseRepayment(it.id, firstDay, it.id, creditors.first().id, 2) }
        val summary =
            emptyLedger
                .copy(
                    account = account.copy(ownerParticipantId = null),
                    participants = people.reversed(),
                    purchases = listOf(debt),
                    repayments = repayments,
                ).summarize()

        assertEquals(ExpenseTransfer(debtors.first().id, creditors.first().id, 1), summary.transfers.first())
        assertEquals(ExpenseTransfer(debtors.last().id, creditors.last().id, 1), summary.transfers.last())
        assertEquals(29, summary.transfers.size)
        val balance = summary.byParticipant.associate { it.participant.id to it.balance }.toMutableMap()
        assertEquals(0L, balance.values.sum())
        summary.transfers.forEach { transfer ->
            balance[transfer.fromId] = balance.getValue(transfer.fromId) + transfer.kopecks
            balance[transfer.toId] = balance.getValue(transfer.toId) - transfer.kopecks
        }
        assertTrue(balance.values.all { it == 0L })
    }

    @Test
    fun `checks arithmetic overflow while building totals and settles minimum representable balance`() {
        val balance =
            emptyLedger
                .copy(
                    purchases = listOf(purchase(1, 1, sasha, listOf(anya))),
                    repayments = listOf(ExpenseRepayment(1, firstDay, masha.id, anya.id, Long.MAX_VALUE)),
                ).summarize()
        assertEquals(Long.MIN_VALUE, balance.byParticipant.single { it.participant == anya }.balance)
        assertEquals(listOf(Long.MAX_VALUE, 1L), balance.transfers.map { it.kopecks })
        assertThrows<ArithmeticException> {
            emptyLedger
                .copy(
                    purchases = listOf(purchase(1, Long.MAX_VALUE, masha, listOf(masha)), purchase(2, 1, anya, listOf(anya))),
                ).summarize()
        }
    }

    @Test
    fun `rejects external references and invalid amounts in a snapshot`() {
        val outsider = ExpenseParticipant(99, "Другой", 4)
        assertThrows<IllegalArgumentException> { emptyLedger.copy(purchases = listOf(purchase(1, 100, outsider, listOf(masha)))) }
        assertThrows<IllegalArgumentException> { emptyLedger.copy(purchases = listOf(purchase(1, 100, masha, listOf(outsider)))) }
        assertThrows<IllegalArgumentException> {
            emptyLedger.copy(
                purchases = listOf(purchase(1, 100, masha, participants, category = food)),
            )
        }
        assertThrows<IllegalArgumentException> {
            emptyLedger.copy(
                repayments = listOf(ExpenseRepayment(1, firstDay, masha.id, outsider.id, 1)),
            )
        }
        assertThrows<IllegalArgumentException> { ExpenseRepayment(1, firstDay, masha.id, masha.id, 1) }
        assertThrows<IllegalArgumentException> { purchase(1, 100, masha, listOf(anya)).copy(shares = listOf(ExpenseShare(anya.id, 99))) }
        assertThrows<IllegalArgumentException> {
            emptyLedger.copy(participants = participants + (1..28).map { ExpenseParticipant((100 + it).toLong(), "Участник $it", it + 2) })
        }
    }

    private fun dacha(): ExpenseLedger =
        emptyLedger.copy(
            categories = listOf(transport, food, leisure),
            purchases =
                listOf(
                    purchase(1, 200_000, masha, participants, firstDay, transport),
                    purchase(2, 50_000, masha, participants, secondDay, transport),
                    purchase(3, 300_000, anya, participants, firstDay, food),
                    purchase(4, 50_000, sasha, listOf(masha, anya), secondDay, leisure, AmountBasis.PER_PARTICIPANT),
                ),
        )

    private fun purchase(
        id: Long,
        kopecks: Long,
        payer: ExpenseParticipant,
        splitBetween: List<ExpenseParticipant>,
        date: LocalDate = firstDay,
        category: ExpenseCategory? = null,
        basis: AmountBasis = AmountBasis.TOTAL,
    ): ExpensePurchase {
        val amount = PurchaseAmount(kopecks, basis)
        return ExpensePurchase(id, date, "Покупка $id", payer.id, amount, allocateShares(amount, splitBetween), category?.id)
    }
}
