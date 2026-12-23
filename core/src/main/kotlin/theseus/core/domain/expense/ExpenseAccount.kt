package theseus.core.domain.expense

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

const val MAX_ACTIVE_EXPENSE_ACCOUNTS = 3
const val MAX_EXPENSE_PARTICIPANTS = 30

data class ExpenseAccount(
    val id: Long,
    val ownerId: Long,
    val name: String,
    val zone: ZoneId,
    val createdAt: Instant,
    val ownerParticipantId: Long? = null,
    val archivedAt: Instant? = null,
    val version: Long = 0,
    val membersChangedAt: Instant? = null,
) {
    init {
        require(name.isNotBlank())
        require(version >= 0)
        require(archivedAt == null || archivedAt >= createdAt)
    }

    val isActive: Boolean get() = archivedAt == null

    /** Закрывает счёт, сохраняя исходную дату создания и часовой пояс. */
    fun archive(at: Instant): ExpenseAccount {
        check(isActive)
        return copy(archivedAt = at, version = Math.incrementExact(version))
    }

    /** Принимает актуальное число открытых счетов владельца, проверенное под блокировкой владельца. */
    fun reopen(activeAccountCount: Int): ExpenseAccount {
        check(!isActive)
        require(activeAccountCount in 0 until MAX_ACTIVE_EXPENSE_ACCOUNTS)
        return copy(archivedAt = null, version = Math.incrementExact(version))
    }
}

data class ExpenseParticipant(
    val id: Long,
    val name: String,
    val position: Int,
    val active: Boolean = true,
    val newExpensesSince: LocalDate? = null,
) {
    init {
        require(name.isNotBlank())
        require(position >= 0)
    }
}

data class ExpenseCategory(
    val id: Long,
    val name: String,
) {
    init {
        require(name.isNotBlank())
    }
}

data class ExpenseShare(
    val participantId: Long,
    val kopecks: Long,
) {
    init {
        require(kopecks >= 0)
    }
}

/** Сохранённые доли действуют до явного перерасчёта покупки или истории счёта. */
data class ExpensePurchase(
    val id: Long,
    val date: LocalDate,
    val description: String,
    val payerId: Long,
    val amount: PurchaseAmount,
    val shares: List<ExpenseShare>,
    val categoryId: Long? = null,
    val voided: Boolean = false,
) {
    val totalKopecks: Long = amount.totalFor(shares.size)

    init {
        require(description.isNotBlank())
        require(shares.map { it.participantId }.distinct().size == shares.size)
        require(shares.fold(0L) { total, share -> Math.addExact(total, share.kopecks) } == totalKopecks)
    }
}

/** Фактически совершённый перевод между двумя участниками. */
data class ExpenseRepayment(
    val id: Long,
    val date: LocalDate,
    val fromId: Long,
    val toId: Long,
    val kopecks: Long,
    val voided: Boolean = false,
) {
    init {
        require(fromId != toId)
        require(kopecks > 0)
    }
}
