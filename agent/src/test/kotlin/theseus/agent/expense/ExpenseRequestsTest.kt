package theseus.agent.expense

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ExpenseRequestsTest {
    @Test
    fun `whole commands distinguish scopes and normalize names`() {
        assertEquals(ExpenseRequest.ListAccounts(false), ExpenseRequests.parse("Покажи  все счета!"))
        assertEquals(ExpenseRequest.ListAccounts(true), ExpenseRequests.parse("покажи архив счетов."))
        assertEquals(ExpenseRequest.DeleteGroup("all"), ExpenseRequests.parse("удали всё общие счета"))
        assertEquals(ExpenseRequest.DeleteGroup("archive"), ExpenseRequests.parse("очистить архив счетов"))
        assertEquals(ExpenseRequest.DeleteGroup("archive"), ExpenseRequests.parse("удали все архивные счета"))
        assertEquals(ExpenseRequest.DeleteGroup(null), ExpenseRequests.parse("удали всё"))
        assertEquals(ExpenseRequest.DeleteAccount("дача", false), ExpenseRequests.parse("Удали счёт «Дача» навсегда!"))
        assertEquals(ExpenseRequest.DeleteAccount(null, true), ExpenseRequests.parse("удали этот счёт"))
        assertEquals(
            ExpenseRequest.DeleteAccount("дача", false, ExpenseAccountStatus.ARCHIVED),
            ExpenseRequests.parse("удали архивный счет Дача"),
        )
        assertEquals(
            ExpenseRequest.DeleteAccount("дача", false, ExpenseAccountStatus.ACTIVE),
            ExpenseRequests.parse("удали открытый счет Дача"),
        )
    }

    @Test
    fun `questions filters conditions and reminders do not authorize group delete`() {
        listOf(
            "удали все счета?",
            "не удаляй все счета",
            "если не нужны, удали все счета",
            "удали все счета кроме Дачи",
            "удали все покупки",
            "удали все напоминания",
            "напомни завтра оплатить счет",
        ).forEach { assertNull(ExpenseRequests.parse(it), it) }
    }
}
