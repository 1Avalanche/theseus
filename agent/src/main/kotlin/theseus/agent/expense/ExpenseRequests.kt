package theseus.agent.expense

internal sealed interface ExpenseRequest {
    data class ListAccounts(
        val archive: Boolean,
    ) : ExpenseRequest

    data class DeleteAccount(
        val name: String?,
        val quoted: Boolean,
        val status: ExpenseAccountStatus? = null,
    ) : ExpenseRequest

    data class DeleteGroup(
        val scope: String?,
    ) : ExpenseRequest {
        fun resolve(
            link: ExpenseLink?,
            recent: ExpenseLink?,
            isReply: Boolean,
        ): String? {
            val view = (link ?: recent)?.view
            val inferred =
                when (view) {
                    "accounts" -> "all"
                    "archive_list" -> "archive"
                    else -> null
                }
            return when {
                !isReply -> scope ?: inferred
                inferred == null || inferred == "archive" && scope == "all" -> null
                else -> scope ?: inferred
            }
        }
    }
}

internal enum class ExpenseAccountStatus {
    ACTIVE,
    ARCHIVED,
}

internal const val DELETE_SCOPE_EXPECTATION = "delete_scope"

internal object ExpenseRequests {
    private val spaces = Regex("[\\s\\p{Z}]+")
    private const val DELETE = "(?:удали|удалить|сотри|стереть)"
    private val group = Regex("$DELETE все (?:общие )?счета(?: навсегда)?")
    private val archive = Regex("(?:очисти(?:ть)? архив(?: счетов)?|$DELETE все архивные счета)(?: навсегда)?")
    private val single = Regex("$DELETE (?:(этот) )?(?:(общий|архивный|открытый|активный) )?счет(?: (.+))?")
    private val qualifiers = Regex("(?U)\\b(?:кроме|если|когда|где|которые|только)\\b")

    fun parse(text: String): ExpenseRequest? {
        val normalized = normalize(text)
        return when {
            normalized in setOf("покажи все счета", "мои счета", "/expenses") -> ExpenseRequest.ListAccounts(false)
            normalized == "покажи архив счетов" -> ExpenseRequest.ListAccounts(true)
            group.matches(normalized) -> ExpenseRequest.DeleteGroup("all")
            archive.matches(normalized) -> ExpenseRequest.DeleteGroup("archive")
            normalized == "удали все" -> ExpenseRequest.DeleteGroup(null)
            '?' in normalized || qualifiers.containsMatchIn(normalized) -> null
            else ->
                single.matchEntire(normalized.removeSuffix(" навсегда"))?.let {
                    val name =
                        it.groupValues[3]
                            .trim()
                            .trim('«', '»', '"')
                            .trim()
                            .ifEmpty { null }
                    val status =
                        when (it.groupValues[2]) {
                            "архивный" -> ExpenseAccountStatus.ARCHIVED
                            "открытый", "активный" -> ExpenseAccountStatus.ACTIVE
                            else -> null
                        }
                    ExpenseRequest.DeleteAccount(name, it.groupValues[1].isNotEmpty(), status)
                }
        }
    }

    fun scopeAnswer(text: String): ExpenseRequest? =
        when (normalize(text)) {
            "архив", "только архив", "архивные счета" -> ExpenseRequest.DeleteGroup("archive")
            "все счета", "все общие счета" -> ExpenseRequest.DeleteGroup("all")
            "один счет", "только один счет" -> ExpenseRequest.DeleteAccount(null, false)
            else -> null
        }

    private fun normalize(text: String): String =
        text
            .normalizedExpenseName()
            .replace(spaces, " ")
            .trimEnd('.', '!')
            .trim()
}
