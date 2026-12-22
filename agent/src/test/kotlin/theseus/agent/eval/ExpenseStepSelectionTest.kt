package theseus.agent.eval

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ExpenseStepSelectionTest {
    private val cases = setOf("step-6", "step-7", "step-8")
    private val models = listOf("haiku", "gemini", "qwen")

    @Test
    fun `filters exact pairs without combining steps and models`() {
        val args = listOf("step-6=haiku", "step-7=gemini")
        val selection = ExpenseStepSelection(args, cases, models)
        assertTrue(selection.includes("step-6", "haiku"))
        assertTrue(selection.includes("step-7", "gemini"))
        assertFalse(selection.includes("step-7", "haiku"))
        assertFalse(selection.includesCase("step-8"))
        assertFalse(selection.includesModel("qwen"))
        assertEquals(selection.suffix, ExpenseStepSelection(args.reversed(), cases, models).suffix)
    }

    @Test
    fun `invalid or duplicate pairs fail and empty arguments preserve existing mode`() {
        for (args in listOf(listOf("step-6"), listOf("step-9=haiku"), listOf("step-6=unknown"), List(2) { "step-6=haiku" })) {
            assertThrows<IllegalArgumentException> { ExpenseStepSelection(args, cases, models) }
        }
        val selection = ExpenseStepSelection(emptyList(), cases, models)
        assertTrue(selection.includes("step-8", "qwen"))
        assertEquals("", selection.suffix)
    }
}
