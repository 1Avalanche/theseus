package theseus.core.application

import theseus.core.domain.expense.ExpenseAccount
import theseus.core.domain.expense.ExpenseCategory
import theseus.core.domain.expense.ExpenseLedger
import theseus.core.domain.expense.ExpenseParticipant
import theseus.core.domain.expense.ExpensePurchase
import theseus.core.domain.expense.ExpenseRepayment
import theseus.core.domain.expense.PurchaseAmount
import java.time.Instant
import java.time.LocalDate

data class NewExpenseAccount(
    val name: String,
    val participants: List<String>,
    val ownerPosition: Int? = null,
)

data class ExpenseRevision(
    val accountId: Long,
    val version: Long,
)

data class ExpenseArchivePosition(
    val archivedAt: Instant,
    val accountId: Long,
)

data class NewExpensePurchase(
    val date: LocalDate,
    val description: String,
    val payerId: Long,
    val amount: PurchaseAmount,
    val participantIds: List<Long>,
    val categoryId: Long? = null,
)

data class NewExpenseRepayment(
    val date: LocalDate,
    val fromId: Long,
    val toId: Long,
    val kopecks: Long,
)

/** Хранилище общих расходов. Владелец передаётся из доверенного контекста. */
@Suppress("TooManyFunctions") // Хранилище одного агрегата с отдельными изменениями журнала.
interface ExpenseRepository {
    suspend fun create(
        ownerId: Long,
        draft: NewExpenseAccount,
        now: Instant,
    ): ExpenseLedger

    suspend fun find(
        ownerId: Long,
        accountId: Long,
    ): ExpenseLedger?

    suspend fun listActive(ownerId: Long): List<ExpenseAccount>

    suspend fun dialogContext(ownerId: Long): List<ExpenseDialogAccount>

    suspend fun deletionSelection(
        ownerId: Long,
        scope: ExpenseDeletionScope,
    ): ExpenseSelection

    suspend fun deleteSelection(
        ownerId: Long,
        scope: ExpenseDeletionScope,
        fingerprint: String,
    ): Int

    suspend fun listArchive(
        ownerId: Long,
        before: ExpenseArchivePosition?,
        limit: Int,
    ): List<ExpenseAccount>

    suspend fun addParticipant(
        ownerId: Long,
        revision: ExpenseRevision,
        name: String,
    ): ExpenseParticipant = addParticipants(ownerId, revision, listOf(name), null).single()

    /**
     * Вся группа и пересчёт прежних долей сохраняются за одну ревизию. Позиция ведущего считается внутри группы.
     * Пустое значение [includePreviousExpenses] означает добавление без явного выбора политики.
     */
    suspend fun addParticipants(
        ownerId: Long,
        revision: ExpenseRevision,
        names: List<String>,
        ownerPosition: Int?,
        includePreviousExpenses: Boolean? = null,
    ): List<ExpenseParticipant>

    suspend fun setParticipantActive(
        ownerId: Long,
        revision: ExpenseRevision,
        participantId: Long,
        active: Boolean,
    ): ExpenseParticipant

    suspend fun addCategory(
        ownerId: Long,
        revision: ExpenseRevision,
        name: String,
    ): ExpenseCategory

    suspend fun addPurchases(
        ownerId: Long,
        revision: ExpenseRevision,
        drafts: List<NewExpensePurchase>,
    ): List<ExpensePurchase>

    suspend fun addRepayment(
        ownerId: Long,
        revision: ExpenseRevision,
        draft: NewExpenseRepayment,
    ): ExpenseRepayment

    /** Пустой черновик аннулирует запись, сохраняя её в журнале. */
    suspend fun editPurchase(
        ownerId: Long,
        revision: ExpenseRevision,
        id: Long,
        draft: NewExpensePurchase?,
    ): ExpensePurchase

    suspend fun editRepayment(
        ownerId: Long,
        revision: ExpenseRevision,
        id: Long,
        draft: NewExpenseRepayment?,
    ): ExpenseRepayment

    suspend fun nameParticipant(
        ownerId: Long,
        revision: ExpenseRevision,
        id: Long,
        name: String,
    ): ExpenseParticipant

    suspend fun identifyOwner(
        ownerId: Long,
        revision: ExpenseRevision,
        participant: Long,
    )

    suspend fun categorize(
        ownerId: Long,
        revision: ExpenseRevision,
        purchases: List<Long>,
        name: String,
    )

    suspend fun archive(
        ownerId: Long,
        revision: ExpenseRevision,
        now: Instant,
    ): ExpenseAccount

    suspend fun reopen(
        ownerId: Long,
        revision: ExpenseRevision,
    ): ExpenseAccount

    /** Удаляет открытый или архивный счёт по подтверждённой версии. */
    suspend fun delete(
        ownerId: Long,
        revision: ExpenseRevision,
    )
}
