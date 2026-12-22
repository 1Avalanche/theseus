package theseus.agent.expense

import kotlinx.serialization.json.Json
import theseus.agent.llm.ToolCall

/** Только совместимые части одного черновика. Остальные пакеты проходят обычную проверку. */
internal object ExpenseIntentNormalizer {
    fun merge(
        calls: List<ToolCall>,
        singleAccount: Boolean = false,
    ): List<ToolCall> {
        if (calls.size !in 2..theseus.agent.pipeline.TurnBudget.MAX_TOOLS) return calls
        val drafts = calls.map { (it.expenseIntent() ?: return calls).accountForGroup() }
        val first = drafts.first()
        val account = first.target()
        if (!sameAccount(drafts, account, singleAccount)) return calls
        val groups = drafts.filter { it.action != "purchase" }
        if (account == null && groups.any { it.action == "create" }) return calls
        if (groups.size > 1 && groups.any { it.action == "create" || it.ownerPosition != null }) return calls
        val names = groups.flatMap { it.names }
        val purchases = drafts.flatMap { it.purchases }
        if (names.distinctBy { it.normalizedExpenseName() }.size != names.size || purchases.distinct().size != purchases.size) return calls
        val combined = (groups.firstOrNull() ?: first).copy(names = names, purchases = purchases)
        return listOf(calls.first().copy(argumentsJson = Json.encodeToString(combined)))
    }

    private fun sameAccount(
        drafts: List<ExpenseIntent>,
        account: String?,
        singleAccount: Boolean,
    ): Boolean {
        if (account == null && !singleAccount) return false
        return drafts.all { it.target() == account && it.compatible() }
    }

    private fun ExpenseIntent.target() =
        (if (action == "create") name ?: account else account)?.normalizedExpenseName()?.takeIf { it.isNotBlank() }

    private fun ExpenseIntent.accountForGroup(): ExpenseIntent {
        val label = name?.trim()?.takeIf { it.isNotEmpty() } ?: return this
        if (action != "add_person" || names.isEmpty()) return this
        if (account != null && account.normalizedExpenseName() != label.normalizedExpenseName()) return this
        return copy(account = account ?: label, name = null)
    }

    private fun ExpenseIntent.compatible(): Boolean {
        val simple = ExpenseIntent(action, account = account, purchases = purchases)
        return when (action) {
            "purchase" -> purchases.isNotEmpty() && this == simple
            "create" ->
                (account == null || name == null || account == name) &&
                    this == simple.copy(name = name, names = names, ownerPosition = ownerPosition)
            "add_person" -> names.isNotEmpty() && this == simple.copy(names = names, ownerPosition = ownerPosition)
            else -> false
        }
    }
}
