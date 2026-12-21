package theseus.core.application

import theseus.core.domain.expense.ExpenseAccount

enum class ExpenseDeletionScope {
    ALL,
    ARCHIVE,
}

/** Состав и версии снимка проверяются под блокировкой владельца. */
data class ExpenseSelection(
    val accounts: List<ExpenseAccount>,
    val fingerprint: String,
) {
    companion object {
        fun of(
            ownerId: Long,
            scope: ExpenseDeletionScope,
            accounts: List<ExpenseAccount>,
        ): ExpenseSelection {
            val ordered = accounts.sortedBy { it.id }
            val fingerprint =
                AccountsService.hashCode(
                    "$ownerId\n$scope\n" + ordered.joinToString("\n") { listOf(it.id, it.version, it.archivedAt).joinToString(":") },
                )
            return ExpenseSelection(ordered, fingerprint)
        }
    }
}

data class ExpenseDialogAccount(
    val name: String,
    val categories: List<String>,
    val people: List<String>,
    val owner: String?,
)
