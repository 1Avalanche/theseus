package theseus.core.domain.expense

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PurchaseAmountTest {
    @Test
    fun `parses rubles without losing a kopeck`() {
        listOf("1 250,50", "1\u00A0250,50", "1\u202F250,50", "1250.50", "1250,5").forEach {
            assertEquals(125_050L, parseRubles(it), it)
        }
        assertEquals(1L, parseRubles("0,01"))
        assertEquals(0L, parseRubles("0"))
        assertEquals(0L, parseRubles("0,00"))
        assertEquals(Long.MAX_VALUE, parseRubles("92233720368547758,07"))
    }

    @Test
    fun `rejects negatives fractional kopecks and overflow`() {
        listOf("-1", "1,005", "1 25", "1e3", "92233720368547758,08").forEach {
            assertNull(parseRubles(it), it)
        }
        assertThrows<ArithmeticException> { PurchaseAmount(Long.MAX_VALUE, AmountBasis.PER_PARTICIPANT).totalFor(2) }
        assertThrows<IllegalArgumentException> { PurchaseAmount(-1, AmountBasis.TOTAL) }
    }

    @Test
    fun `distinguishes total from amount per participant when composition changes`() {
        val total = PurchaseAmount(100_000, AmountBasis.TOTAL)
        val perParticipant = PurchaseAmount(50_000, AmountBasis.PER_PARTICIPANT)
        assertEquals(100_000L, total.totalFor(2))
        assertEquals(100_000L, perParticipant.totalFor(2))
        assertEquals(100_000L, total.totalFor(3))
        assertEquals(150_000L, perParticipant.totalFor(3))
    }

    @Test
    fun `keeps zero shares and awards remaining kopecks in join order`() {
        val participants =
            listOf(
                ExpenseParticipant(12, "Аня", 1),
                ExpenseParticipant(33, "Маша", 0),
                ExpenseParticipant(7, "Саша", 2),
            )
        val amount = PurchaseAmount(1, AmountBasis.TOTAL)
        val shares = listOf(ExpenseShare(33, 1), ExpenseShare(12, 0), ExpenseShare(7, 0))
        assertEquals(shares, allocateShares(amount, participants))
        assertEquals(shares, allocateShares(amount, participants.reversed()))
        assertThrows<IllegalArgumentException> { allocateShares(amount, emptyList()) }
        assertThrows<IllegalArgumentException> { allocateShares(amount, listOf(participants[0], participants[0])) }
    }
}
