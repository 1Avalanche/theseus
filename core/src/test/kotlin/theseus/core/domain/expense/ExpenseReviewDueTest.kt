package theseus.core.domain.expense

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import theseus.core.application.expense.expenseReviewDue
import java.time.Instant
import java.time.ZoneId

class ExpenseReviewDueTest {
    @Test
    fun `preserves the local hour on the last day of nonleap and leap February`() {
        assertDue("2027-01-31T12:15:00Z", "Asia/Yekaterinburg", "2027-02-28T12:15:00Z")
        assertDue("2028-01-31T12:15:00Z", "Asia/Yekaterinburg", "2028-02-29T12:15:00Z")
    }

    @Test
    fun `moves a skipped local hour forward and selects first occurrence when repeated`() {
        assertDue("2026-09-25T00:30:00Z", "Europe/Berlin", "2026-10-25T00:30:00Z")
        assertDue("2022-02-27T01:30:00Z", "Europe/Berlin", "2022-03-27T01:30:00Z")
    }

    private fun assertDue(
        created: String,
        zone: String,
        due: String,
    ) {
        val account = ExpenseAccount(1, 2, "Дача", ZoneId.of(zone), Instant.parse(created))
        assertEquals(Instant.parse(due), expenseReviewDue(account))
    }
}
