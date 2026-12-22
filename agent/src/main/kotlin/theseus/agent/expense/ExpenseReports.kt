package theseus.agent.expense

import kotlinx.serialization.json.JsonObject
import theseus.agent.core.CoreUser
import theseus.agent.system.BotReply
import java.time.Clock

/** Отчёты строятся по одному снимку. Возвраты влияют на долги, но не на потраченное. */
internal class ExpenseReports(
    private val cards: ExpenseCards,
    private val render: ExpenseRender,
    private val clock: Clock,
) {
    suspend fun participants(
        user: CoreUser,
        event: String,
        snapshot: JsonObject,
    ): BotReply {
        val people = ExpensePeople(snapshot)
        val account = snapshot.obj("account").requiredNumber("id")
        val buttons =
            snapshot.rows("people").map { row ->
                val id = row.requiredNumber("id")
                val body = JsonObject(request("report", account) + ("person" to row.getValue("id")))
                cards.button(user, "$event:person:$id", people.label(id), "person", body, clock.instant())
            }
        // У сообщения с inline-клавиатурой Telegram должен быть непустой текст.
        val text = if (buttons.isEmpty()) render.text("report_empty") else "\u2063"
        return cards.linked(BotReply(text, buttons.chunked(2)), ExpenseLink(account, view = "person"))
    }

    fun report(
        snapshot: JsonObject,
        person: Long? = null,
    ): BotReply {
        val account = snapshot.obj("account")
        val people = ExpensePeople(snapshot)
        val entries =
            snapshot
                .rows("purchases")
                .filter { !it.boolean("voided") && (person == null || it.number("payer") == person) }
                .sortedWith(compareBy({ it.string("date") }, { it.number("id") }))
        val title =
            render.text(
                "report_title",
                "name" to account.string("name").orEmpty(),
                "total" to money(snapshot.requiredNumber("total")),
            )
        val lines = if (person == null) byDate(entries, people) else byPerson(entries, people, person)
        val links =
            entries.map { row ->
                EntryLink("purchase", row.requiredNumber("id"), row.string("description")?.takeIf { person != null })
            }
        val link = ExpenseLink(account.requiredNumber("id"), links, view = "report")
        return cards.linkedJournal(listOf(title) + lines.ifEmpty { listOf(render.text("no_purchases")) }, emptyList(), link)
    }

    private fun byPerson(
        entries: List<JsonObject>,
        people: ExpensePeople,
        person: Long,
    ): List<String> {
        val name = people.label(person).ifBlank { clarify("stale") }
        val total = entries.sumOf { it.requiredNumber("total") }
        val header = render.text("report_paid", "person" to name, "total" to money(total))
        return listOf(header) +
            entries.mapIndexed { index, row ->
                render.text(
                    "report_entry",
                    "number" to (index + 1).toString(),
                    "date" to displayDate(row.string("date")),
                    "total" to money(row.requiredNumber("total")),
                    "description" to row.string("description").orEmpty(),
                    "shares" to beneficiaries(row, people),
                )
            }
    }

    private fun byDate(
        entries: List<JsonObject>,
        people: ExpensePeople,
    ): List<String> =
        buildList {
            entries.groupBy { it.string("date") }.forEach { (date, purchases) ->
                if (isNotEmpty()) add("")
                add(displayDate(date))
                for (row in purchases) {
                    val payment =
                        render.text(
                            "report_payment",
                            "person" to people.label(row.requiredNumber("payer")),
                            "total" to money(row.requiredNumber("total")),
                            "description" to row.string("description").orEmpty(),
                            "shares" to beneficiaries(row, people),
                        )
                    add("    $payment")
                }
            }
        }

    private fun beneficiaries(
        row: JsonObject,
        people: ExpensePeople,
    ): String {
        val ids = row.rows("shares").map { it.requiredNumber("person") }
        return if (ids.toSet() == people.active().toSet()) {
            render.text("report_all")
        } else {
            ids.joinToString(", ", transform = people::label)
        }
    }
}
