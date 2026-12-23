package theseus.agent.expense

import kotlinx.serialization.json.JsonObject

internal fun ExpenseRender.edit(
    snapshot: JsonObject,
    before: JsonObject,
    after: JsonObject,
    number: Int?,
): List<String> {
    val purchase = before.string("kind") == "purchase"
    val people = ExpensePeople(snapshot)
    val oldTitle = before.string("description") ?: text("repayment_name")
    val newTitle = after.string("description") ?: oldTitle
    val name = if (number == null) oldTitle else text("edit_number", "number" to number.toString(), "name" to oldTitle)
    val title = if (oldTitle == newTitle) html("edit_entry", "name" to name) else html("edit_renamed", "old" to name, "new" to newTitle)
    val account = snapshot.obj("account")
    val oldDate = date(before.string("date"), account)
    val newDate = date(after.string("date"), account)
    val amountKey = if (purchase) "total" else "kopecks"
    val oldAmount = before.requiredNumber(amountKey)
    val newAmount = after.requiredNumber(amountKey)
    val roles = if (purchase) listOf("payer") else listOf("from", "to")
    val metadata = mutableListOf<String>()
    val changes = mutableListOf<String>()
    if (oldDate == newDate) metadata += escapeExpenseHtml(oldDate) else changes += editChange("edit_date", oldDate, newDate)
    for (role in roles) {
        val old = before.requiredNumber(role)
        val new = after.requiredNumber(role)
        if (old == new) {
            metadata += html(role, "name" to people.label(old))
        } else {
            changes += editChange("edit_$role", people.label(old), people.label(new))
        }
    }
    if (oldAmount != newAmount) changes += editChange("edit_amount", money(oldAmount), money(newAmount))
    changes += shareChanges(before, after, people)
    val context = if (metadata.isEmpty()) title else "$title\n<i>${metadata.joinToString(" · ")}</i>"
    val diff = changes.joinToString("\n").ifEmpty { text("edit_no_changes").takeIf { oldTitle == newTitle }.orEmpty() }
    val total =
        if (purchase && oldAmount != newAmount) {
            val projected = snapshot.requiredNumber("total").toBigInteger() - oldAmount.toBigInteger() + newAmount.toBigInteger()
            html("edit_total", "total" to money(projected))
        } else {
            ""
        }
    return listOf(heading(snapshot, "edit_heading"), context, diff, total)
}

private fun ExpenseRender.editChange(
    field: String,
    old: String,
    new: String,
): String = html("edit_change", "field" to text(field), "old" to old, "new" to new)

private fun ExpenseRender.shareChanges(
    before: JsonObject,
    after: JsonObject,
    people: ExpensePeople,
): List<String> {
    val oldShares = before.shareAmounts()
    val newShares = after.shareAmounts()
    val changes =
        (oldShares.keys + newShares.keys).mapNotNull { id ->
            val old = oldShares[id]
            val new = newShares[id]
            if (old == new) {
                null
            } else {
                html(
                    "edit_change",
                    "field" to text("edit_share", "name" to people.label(id)),
                    "old" to (old?.let(::money) ?: "—"),
                    "new" to (new?.let(::money) ?: "—"),
                )
            }
        }
    val oldPerPerson = before.boolean("per_participant")
    val newPerPerson = after.boolean("per_participant")

    fun basis(perPerson: Boolean) = text(if (perPerson) "edit_per_person" else "edit_per_total")

    return if (oldPerPerson == newPerPerson) changes else changes + editChange("edit_basis", basis(oldPerPerson), basis(newPerPerson))
}
