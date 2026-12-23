package theseus.agent.expense

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import theseus.agent.llm.ToolCall

class ExpenseTurnDraftTest {
    @Test
    fun `a separator before price proposes positive amount while a real minus is rejected`() {
        val text = "Олег за уголь -700р"
        val draft = purchase("-700").withExpenseTurnFacts(text, null, emptyList())
        val intent = requireNotNull(draft.expenseIntent())
        assertEquals("700", intent.purchases.single().amount)
        intent.requireNonNegativePurchaseAmounts(text)
        intent.requireNonNegativePurchaseAmounts("Олег - 700 уголь")
        intent.requireNonNegativePurchaseAmounts("Олег заплатил за уголь - 700")
        for (negative in listOf("Олег за уголь −700р", "Олег за уголь минус 700 рублей", "-700 за уголь от Олега")) {
            assertThrows<ExpenseClarification> { intent.requireNonNegativePurchaseAmounts(negative) }
        }
        assertThrows<ExpenseClarification> { requireNotNull(purchase("-700").expenseIntent()).requireNonNegativePurchaseAmounts("-700") }
    }

    @Test
    fun `an explicitly free purchase can be recorded while an invented zero stays unknown`() {
        val tool = purchase("0")
        assertNull(
            tool
                .withExpenseTurnFacts("Олег заплатил за уголь", null, emptyList())
                .expenseIntent()
                ?.purchases
                ?.single()
                ?.amount,
        )
        val free = requireNotNull(tool.withExpenseTurnFacts("Олег за уголь 0", null, emptyList()).expenseIntent())
        assertEquals(0L, expenseKopecks(requireNotNull(free.purchases.single().amount), null))
    }

    @Test
    fun `a payment without a subject stays incomplete even if the model adds a description`() {
        val tool =
            ToolCall(
                "1",
                EXPENSE_TOOL,
                """{"action":"purchase","purchases":[{"amount":"3000","description":"покупка","payer":"Саша"}],"account":"Сочи"}""",
            )
        for (text in listOf("Сочи - Саша оплатил 3000", "Саша оплатил 3 000 ₽.")) {
            val draft = requireNotNull(tool.withExpenseTurnFacts(text, null, emptyList()).expenseIntent()).purchases.single()
            assertNull(draft.description)
            assertEquals("3000", draft.amount)
            assertEquals("Саша", draft.payer)
        }

        val explicit = requireNotNull(tool.withExpenseTurnFacts("Сочи - Саша оплатил 3000 за покупку", null, emptyList()).expenseIntent())
        assertEquals("покупка", explicit.purchases.single().description)
    }

    @Test
    fun `full list without restrictions is equivalent to default split`() {
        val account = Json.parseToJsonElement("""{"name":"Дача","people":["Олег","Катя"],"owner":"Олег"}""").jsonObject
        val tool =
            ToolCall(
                "1",
                EXPENSE_TOOL,
                """{"action":"purchase","purchases":[{"description":"уголь","amount":"700","payer":"Олег","people":["я","Катя"]}]}""",
            )
        val plain = requireNotNull(tool.withExpenseTurnFacts("Олег за уголь 700", "Дача", listOf(account)).expenseIntent())
        assertEquals("Дача", plain.account)
        assertFalse(plain.needsSplitEvidence("Олег за уголь 700"))
        assertTrue(plain.purchases.single().all)
        val limited = requireNotNull(tool.withExpenseTurnFacts("Олег за уголь 700 без Кати", "Дача", listOf(account)).expenseIntent())
        assertEquals(listOf("я", "Катя"), limited.purchases.single().people)
    }

    private fun purchase(amount: String) =
        ToolCall("1", EXPENSE_TOOL, """{"action":"purchase","purchases":[{"description":"уголь","payer":"Олег","amount":"$amount"}]}""")
}
