package theseus.agent.expense

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import theseus.agent.llm.ToolCall
import theseus.agent.pipeline.ReminderRequests

class ExpenseInterpretationTest {
    @Test
    fun `payer quote alone cannot justify a personal expense`() {
        val item = PurchaseIntent("вода", "600", payer = "Настя", people = listOf("Настя"), splitEvidence = "я (Настя) 600 за воду")
        val intent = ExpenseIntent("purchase", purchases = listOf(item))
        assertTrue(intent.needsSplitEvidence("еще я (Настя) 600 за воду"))
        for (alias in listOf(item.copy(payer = "я"), item.copy(people = listOf("я")))) {
            assertTrue(intent.copy(purchases = listOf(alias)).needsSplitEvidence("еще я (Настя) 600 за воду"))
        }
        val personal = intent.copy(purchases = listOf(item.copy(splitEvidence = "себе")))
        assertFalse(personal.needsSplitEvidence("я (Настя) 600 себе за воду"))
    }

    @Test
    fun `missing price survives only when the priced purchase matches`() {
        val vegetables = PurchaseIntent("овощи", "800", payer = "Оля")
        val intent = ExpenseIntent("add_person", names = listOf("Оля"), purchases = listOf(vegetables))
        val text = "еще добавь Олю, она купила уголь и 800 отдала за овощи"
        assertEquals(listOf(PurchaseIntent("уголь", payer = "Оля"), vegetables), intent.withMissingPurchase(text).purchases)
        assertEquals(intent, intent.withMissingPurchase(text.replace("800", "900")))
        assertEquals(intent, intent.withMissingPurchase(text.replace("купила", "не купила")))
        assertEquals(intent, intent.withMissingPurchase(text.replace("овощи", "фрукты")))
        assertEquals(intent, intent.withMissingPurchase(text.replace("уголь", "овощи")))
        assertEquals(80000L, expenseKopecks("800", "₽"))
        assertThrows<ExpenseClarification> { expenseKopecks("800", "USD") }
    }

    @Test
    fun `one purchase can use a self reference grounded in the same amount`() {
        val intent = ExpenseIntent("purchase", purchases = listOf(PurchaseIntent("вода", "600", people = listOf("я", "Катя"))))
        val named = intent.withCurrentPayer("еще я (Настя) 600 за воду").purchases.single()
        assertEquals("Настя", named.payer)
        assertEquals(listOf("Настя", "Катя"), named.people)
        assertEquals(
            "я",
            intent
                .withCurrentPayer("я 600 вода")
                .purchases
                .single()
                .payer,
        )
        assertEquals(intent, intent.withCurrentPayer("я (Настя) 900 за воду"))
        assertEquals(intent, intent.withCurrentPayer("Катя 600 за воду, и я тоже"))
    }

    @Test
    fun `edit target only resolves an unambiguous matching row`() {
        val intent = ExpenseIntent("edit_purchase", purchases = listOf(PurchaseIntent("шоколадки", "600")))
        val report = ExpenseLink(1L, listOf(EntryLink("purchase", 4, "пляж"), EntryLink("purchase", 5, "шоколадки")), view = "report")
        val resolved = intent.withEditTarget("и шоколадки 600 на самом деле", report, 2)
        assertEquals(2, resolved.number)
        assertEquals(null, resolved.purchases.single().description)
        assertEquals(intent, intent.withEditTarget("пляж и шоколадки", report, null))
        assertEquals(intent, intent.withEditTarget("шоколадки 600", null, 2))
        assertThrows<ExpenseClarification> { intent.withEditTarget("шоколадки 600", report, 1) }
        assertThrows<ExpenseClarification> { intent.copy(number = 1).withEditTarget("шоколадки 600", report, null) }
    }

    @Test
    fun `each new purchase needs its own split evidence`() {
        fun needs(
            text: String,
            item: PurchaseIntent,
        ) = ExpenseIntent("purchase", purchases = listOf(item)).needsSplitEvidence(text)
        val museum = PurchaseIntent("музей", "500", payer = "Лена", except = listOf("Дима"))
        val taxi = PurchaseIntent("такси", "500", payer = "Оля", people = listOf("Оля"))
        assertTrue(needs("Лена 500 музей", museum))
        assertFalse(needs("Лена 500 музей, тоже без Димы", museum))
        assertTrue(needs("Лена 500 музей", museum.copy(splitEvidence = "без Димы")))
        assertTrue(needs("Лена 500 музей", museum.copy(splitEvidence = "музей")))
        assertTrue(needs("Оля 500 такси", taxi))
        assertFalse(needs("Оля 1000 только на себя", taxi.copy(splitEvidence = "только на себя")))
        assertFalse(needs("и еще ей кофе 300", taxi.copy(splitEvidence = "ей")))
        assertFalse(needs("я себе 600 вода", taxi.copy(payer = "я", people = listOf("я"))))
        assertFalse(needs("на тех же", museum.copy(splitEvidence = "на тех же")))
        assertFalse(ExpenseIntent("edit_purchase", purchases = listOf(taxi)).needsSplitEvidence("исправь на 700"))
    }

    @Test
    fun `empty and padded account names are normalized before routing`() {
        fun parsed(name: String) = ToolCall("1", EXPENSE_TOOL, """{"action":"purchase","account":"$name"}""").expenseIntent()
        assertEquals(null, parsed("  ")?.account)
        assertEquals("Казань", parsed(" Казань ")?.account)
    }

    @Test
    fun `only compatible expense fragments become a single draft`() {
        val create = ToolCall("1", EXPENSE_TOOL, """{"action":"create","name":"Дача","names":["Аня","Я"]}""")
        val food = ToolCall("2", EXPENSE_TOOL, """{"action":"purchase","account":"дача","purchases":[{"amount":"200","payer":"Аня"}]}""")
        val water = food.copy(id = "3", argumentsJson = food.argumentsJson.replace("200", "500"))
        val add = ToolCall("4", EXPENSE_TOOL, """{"action":"add_person","account":"дача","names":["Оля"]}""")
        val join = add.copy(id = "5", argumentsJson = add.argumentsJson.replace("Оля", "Ира"))

        fun merge(vararg calls: ToolCall) = ExpenseIntentNormalizer.merge(calls.toList())
        assertEquals(
            2,
            merge(create, food, water)
                .single()
                .expenseIntent()
                ?.purchases
                ?.size,
        )
        assertEquals(
            2,
            merge(food, water)
                .single()
                .expenseIntent()
                ?.purchases
                ?.size,
        )
        assertEquals(listOf("Оля", "Ира"), merge(add, join).single().expenseIntent()?.names)
        val unnamed = listOf(food, water).map { it.copy(argumentsJson = it.argumentsJson.replace("\"account\":\"дача\",", "")) }
        assertEquals(2, ExpenseIntentNormalizer.merge(unnamed).size)
        assertEquals(1, ExpenseIntentNormalizer.merge(unnamed, singleAccount = true).size)
        assertEquals(2, merge(food, food).size)
        assertEquals(2, merge(add, food.copy(name = "delete_reminder")).size)
        assertEquals(2, merge(add, food.copy(argumentsJson = food.argumentsJson.replace("дача", "Сочи"))).size)
        assertEquals(2, merge(add, food.copy(argumentsJson = """{"action":"delete_account","account":"дача"}""")).size)
    }

    @Test
    fun `breakfast is not tomorrow`() {
        assertFalse(ReminderRequests.requestsCreation("Сережа еще 1800 за завтрак в Питере"))
        assertTrue(ReminderRequests.requestsCreation("завтра в 10 купить билеты обратно"))
    }

    @Test
    fun `opening needs a group or account and a purchase cannot replay create`() {
        assertTrue(requestsAccount("заведи дачу"))
        assertTrue(requestsAccount("заведи дачу. я и Маша. я 1000 продукты"))
        assertTrue(requestsAccount("новый счет Казань. создай плиз, нас четверо - я, Лена, Максим и Дима"))
        assertFalse(requestsAccount("сделай отчет по покупкам"))
        assertFalse(requestsAccount("не создавай новый счет"))
        val intent = ExpenseIntent("create", name = "Дача", names = listOf("Оля", "Паша"))
        assertFalse(intent.describesNewGroup("Дача, мы с Олей заплатили 500"))
        assertTrue(intent.incomplete("создай счет Дача. я 2300 билеты"))
        assertFalse(intent.incomplete("создай счет Дача, нас 2"))
        assertEquals(intent, intent.withSpeaker("создай счет Дача. Оля и Паша", "Оля"))
    }

    @Test
    fun `ambiguous edits and changed prior amount require clarification`() =
        runTest {
            val link = ExpenseLink(1L, listOf(EntryLink("purchase", 4, "пляж"), EntryLink("purchase", 5, "шоколадки")), view = "report")
            val calls =
                listOf(
                    ToolCall("1", EXPENSE_TOOL, """{"action":"edit_purchase","number":1,"purchases":[{"amount":"1500"}]}"""),
                    ToolCall("2", EXPENSE_TOOL, """{"action":"edit_purchase","number":2,"purchases":[{"amount":"600"}]}"""),
                )
            val both = currentCorrection(calls, link, "пляж 1500 и шоколадки 600") { _, _ -> error("Две явные правки") }
            assertEquals(calls, both)
            val changed =
                currentCorrection(calls, link, "и шоколадки 600 на самом деле") { account, entry ->
                    assertEquals(1L, account)
                    assertEquals(4L, entry)
                    buildJsonObject {
                        put("description", "пляж")
                        put("total", 130000)
                    }
                }
            assertEquals(calls, changed)
        }
}
