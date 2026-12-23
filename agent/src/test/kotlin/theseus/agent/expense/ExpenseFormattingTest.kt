package theseus.agent.expense

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.xml.sax.InputSource
import theseus.agent.texts.Texts
import java.io.StringReader
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import javax.xml.parsers.DocumentBuilderFactory

class ExpenseFormattingTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-23T12:00:00Z"), ZoneOffset.UTC)
    private val render = ExpenseRender(Texts.load("expense/texts.properties"), clock)
    private val snapshot =
        json(
            """{"account":{"id":8,"name":"Дача & <все> {section}"},"total":2900000,"count":7,"operation_count":8,
            "people":[{"id":10,"name":"Настя","active":true},{"id":11,"name":"Оля","active":true},
            {"id":12,"name":"Паша","active":true}]}""",
        )
    private val purchase =
        json(
            """{"kind":"purchase","description":"Кофе <&>","date":"2026-12-21","total":75000,"payer":12,
            "shares":[{"person":10,"kopecks":25000},{"person":11,"kopecks":25000},{"person":12,"kopecks":25000}]}""",
        )

    @Test
    fun `summary escapes names and uses the operation count including repayments`() {
        val html = render.summary(snapshot, "brief").joinToString("\n\n")
        assertEquals(
            "Счёт / Дача & <все> {section}\n\n29 000 ₽\n8 операций · 3 участника\n\nНастя, Оля, Паша",
            parsedText(html),
        )
        assertEquals("+1 234,50 ₽", signedMoney(123450))
        assertEquals("−1 234,50 ₽", signedMoney(-123450))
        assertEquals("0 ₽", signedMoney(0))
    }

    @Test
    fun `new purchase hides the default split and shows subsets and unequal shares`() {
        assertEquals(
            "Кофе <&> — 750 ₽\n\nОплата: Паша",
            parsedText(render.entry(snapshot, purchase, draft = true)),
        )
        val subset =
            json("""{"shares":[{"person":10,"kopecks":37500},{"person":12,"kopecks":37500}]}""")
        val unequal =
            json("""{"shares":[{"person":10,"kopecks":25000},{"person":12,"kopecks":50000}]}""")
        assertTrue(parsedText(render.entry(snapshot, JsonObject(purchase + subset), draft = true)).endsWith("За: Настя, Паша"))
        assertTrue(parsedText(render.entry(snapshot, JsonObject(purchase + unequal), draft = true)).endsWith("Настя — 250 ₽\nПаша — 500 ₽"))
        assertTrue(parsedText(render.entry(snapshot, purchase)).endsWith("Все · по 250 ₽"))
        assertTrue(parsedText(render.entry(snapshot, JsonObject(purchase + subset))).endsWith("Настя, Паша · по 375 ₽"))
    }

    @Test
    fun `editing shows changed fields and added or removed shares exactly once`() {
        val updated =
            json(
                """{"kind":"purchase","description":"Чай","date":"2026-12-22","total":124350,"payer":10,
                "shares":[{"person":10,"kopecks":25000},{"person":12,"kopecks":99350}]}""",
            )
        val html = render.edit(snapshot, purchase, updated, 4).joinToString("\n\n")
        val text = parsedText(html)
        assertTrue(text.contains("№4. Кофе <&> → Чай"))
        assertTrue(text.contains("Дата: 21 декабря, понедельник → 22 декабря, вторник"))
        assertTrue(text.contains("Оплата: Паша → Настя"))
        assertTrue(text.contains("Сумма: 750 ₽ → 1 243,50 ₽"))
        assertTrue(text.contains("Доля · Оля: 250 ₽ → —"))
        assertFalse(text.contains("Доля · Настя"))
        assertTrue(text.endsWith("Новый итог: 29 493,50 ₽"))
        assertTrue(html.contains("→ <b>1 243,50 ₽</b>"))
    }

    @Test
    fun `journal keeps repayments and distinguishes voided operations`() {
        val repayment = json("""{"kind":"repayment","from":10,"to":11,"kopecks":25000,"voided":true}""")
        val html = render.entry(snapshot, repayment, number = 2)
        assertEquals("2. Возврат — 250 ₽\nНастя → Оля\nАннулировано", parsedText(html))
        assertTrue(html.startsWith("<s>"))
        assertTrue(html.endsWith("</s>\n<i>Аннулировано</i>"))
    }

    @Test
    fun `an oversized quote keeps its text and valid markup across telegram messages`() {
        val name = "🧾 & <счёт> {total}".repeat(450)
        val quote = "<blockquote expandable><b>${escapeExpenseHtml(name)}</b></blockquote>"
        val pages = expensePages(listOf(quote))
        assertTrue(pages.size > 1)
        assertEquals(name, pages.joinToString("") { parsedText(it) })
        assertTrue(pages.all { plainExpenseHtml(it).length <= 4000 && it.startsWith("<blockquote expandable>") })
    }

    private fun parsedText(html: String): String {
        val xml = "<message>$html</message>".replace("<blockquote expandable>", """<blockquote expandable="true">""")
        return DocumentBuilderFactory
            .newInstance()
            .newDocumentBuilder()
            .parse(InputSource(StringReader(xml)))
            .documentElement.textContent
    }

    private fun json(raw: String) = Json.parseToJsonElement(raw).jsonObject
}
