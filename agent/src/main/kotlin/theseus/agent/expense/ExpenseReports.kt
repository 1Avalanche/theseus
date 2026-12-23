package theseus.agent.expense

import kotlinx.serialization.json.JsonObject
import theseus.agent.system.BotReply

/** Отчёты строятся по одному снимку. Возвраты влияют на остаток долга и учитываются отдельно от покупок. */
internal class ExpenseReports(
    private val cards: ExpenseCards,
    private val render: ExpenseRender,
) {
    fun participants(
        snapshot: JsonObject,
        person: Long? = null,
    ): BotReply {
        val entries = purchases(snapshot).filter { person == null || it.number("payer") == person || person in it.shareAmounts() }
        val balances = snapshot.rows("balances").associateBy { it.requiredNumber("person") }
        val people = ExpensePeople(snapshot)
        val account = snapshot.obj("account")
        val sections =
            snapshot
                .rows("people")
                .filter { person == null || it.number("id") == person }
                .flatMap { row -> participant(row, balances[row.requiredNumber("id")], people, entries, account) }
        val blocks =
            listOf(
                render.heading(snapshot, "button.person"),
                render.html("report_total", "total" to money(snapshot.requiredNumber("total"))),
            ).map(::ExpenseBlock) + sections.ifEmpty { listOf(ExpenseBlock(render.text("report_empty"))) }
        return reply(snapshot, blocks, entries)
    }

    fun report(
        snapshot: JsonObject,
        person: Long? = null,
    ): BotReply {
        if (person != null) return participants(snapshot, person)
        val entries = purchases(snapshot)
        val people = ExpensePeople(snapshot)
        val account = snapshot.obj("account")
        val sections =
            entries.withIndex().groupBy { it.value.string("date") }.flatMap { (date, purchases) ->
                val heading =
                    render.html(
                        "report_day",
                        "date" to render.date(date, account),
                        "total" to money(purchases.sumOf { it.value.requiredNumber("total") }),
                    )
                val operations =
                    purchases.map { (index, row) ->
                        val payment =
                            render.html(
                                "report_payment",
                                "number" to (index + 1).toString(),
                                "description" to row.string("description").orEmpty(),
                                "total" to money(row.requiredNumber("total")),
                                "payer" to people.label(row.requiredNumber("payer")),
                            )
                        val detail = listOfNotNull(payment, render.distribution(row, people, draft = true)).joinToString("\n")
                        ExpenseBlock(detail, setOf(index + 1))
                    }
                expenseBlockPages(operations, separator = "\n\n", limit = REPORT_SECTION_LIMIT)
                    .map { page -> page.copy(html = "<blockquote expandable>$heading\n\n${page.html}</blockquote>") }
            }
        val blocks =
            listOf(
                render.heading(snapshot, "button.date"),
                render.html("report_total", "total" to money(snapshot.requiredNumber("total"))),
            ).map(::ExpenseBlock) + sections.ifEmpty { listOf(ExpenseBlock(render.text("no_purchases"))) }
        return reply(snapshot, blocks, entries)
    }

    private fun participant(
        row: JsonObject,
        balance: JsonObject?,
        people: ExpensePeople,
        entries: List<JsonObject>,
        account: JsonObject,
    ): List<ExpenseBlock> {
        val id = row.requiredNumber("id")
        val header =
            render.html("report_person", "name" to people.label(id), "balance" to signedMoney(balance?.number("balance") ?: 0))
        val amounts =
            render.html(
                "report_person_amounts",
                "paid" to money(balance?.number("paid") ?: 0),
                "share" to money(balance?.number("share") ?: 0),
            )
        val status = if (row.boolean("active")) "" else "\n" + render.html("report_person_inactive")
        val summary = "$header$status\n$amounts"
        val details = entries.mapIndexedNotNull { index, entry -> participantEntry(entry, index + 1, id, people, account) }
        val quotes =
            expenseBlockPages(details, separator = "\n\n", limit = REPORT_SECTION_LIMIT).map { part ->
                part.copy(html = "<blockquote expandable>${render.html("report_details")}\n${part.html}</blockquote>")
            }
        val first = quotes.firstOrNull() ?: return listOf(ExpenseBlock(summary))
        return listOf(first.copy(html = "$summary\n${first.html}")) + quotes.drop(1)
    }

    private fun participantEntry(
        row: JsonObject,
        number: Int,
        person: Long,
        people: ExpensePeople,
        account: JsonObject,
    ): ExpenseBlock? {
        val paid = row.number("total")?.takeIf { row.number("payer") == person }
        val share = row.shareAmounts()[person]
        if (paid == null && share == null) return null
        val details =
            listOfNotNull(
                render.date(row.string("date"), account),
                paid?.let { render.text("report_detail_paid", "amount" to money(it)) },
                share?.let { render.text("report_detail_share", "amount" to money(it)) },
            )
        val entry =
            render.html(
                "report_person_entry",
                "number" to number.toString(),
                "description" to row.string("description").orEmpty(),
                "details" to details.joinToString(" · "),
            )
        val distribution = paid?.let { render.distribution(row, people, draft = true) }
        return ExpenseBlock(listOfNotNull(entry, distribution).joinToString("\n"), setOf(number))
    }

    private fun reply(
        snapshot: JsonObject,
        blocks: List<ExpenseBlock>,
        entries: List<JsonObject>,
    ): BotReply {
        val account = snapshot.obj("account").requiredNumber("id")
        val note = if (entries.isEmpty()) emptyList() else listOf(ExpenseBlock(render.html("journal_reply")))
        val parts =
            expenseBlockPages(blocks.take(2) + note + blocks.drop(2)).map { page ->
                val links =
                    page.numbers.sorted().map { number ->
                        val row = entries[number - 1]
                        EntryLink("purchase", row.requiredNumber("id"), row.string("description"), number)
                    }
                cards.formattedPart(page.html, emptyList(), ExpenseLink(account, links, view = "report"))
            }
        return BotReply(parts.joinToString("\n") { it.reply.text }, parts = parts)
    }

    private fun purchases(snapshot: JsonObject): List<JsonObject> =
        snapshot.rows("purchases").filterNot { it.boolean("voided") }.sortedWith(compareBy({ it.string("date") }, { it.number("id") }))

    private companion object {
        const val REPORT_SECTION_LIMIT = 3000
    }
}
