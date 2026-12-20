package theseus.core.adapters.db

import theseus.core.application.NotifyResult
import theseus.core.application.expense.ExpenseReviewRef
import theseus.core.application.expense.ExpenseReviewRepository
import theseus.core.application.expense.expenseReviewDue
import theseus.core.application.requireActiveProfile
import theseus.core.domain.expense.ExpenseAccount
import theseus.core.domain.user.UserStatus
import java.sql.Connection
import java.time.Duration
import java.time.Instant

/** Удерживает блокировку владельца от чтения статуса до фиксации результата доставки. */
@Suppress("MagicNumber") // Позиции параметров JDBC.
class ExpenseReviewStore(
    private val db: CoreDatabase,
) : ExpenseReviewRepository {
    private val users = ExposedUserRepository(db)

    override suspend fun due(at: Instant): List<ExpenseReviewRef> {
        initializeLegacyAccounts()
        return db.tx {
            val jdbc = connection.connection as Connection
            jdbc
                .prepareStatement(
                    """select r.user_id,r.account_id from expense_monthly_reviews r
               join expense_accounts a on a.user_id=r.user_id and a.id=r.account_id join users u on u.id=r.user_id
               where r.due_at<=? and r.delivered_at is null and r.answered_at is null
                 and (r.retry_after is null or r.retry_after<=? or u.updated_at>r.retry_after-interval '1 day')
                 and a.archived_at is null and u.status='ACTIVE' and u.role in ('USER','ADMIN')
                 and u.gender in ('MALE','FEMALE','UNSPECIFIED') and u.timezone is not null
               order by r.due_at,r.account_id limit ?""",
                ).use { statement ->
                    statement.setObject(1, at.toUtc())
                    statement.setObject(2, at.toUtc())
                    statement.setInt(3, BATCH)
                    statement.executeQuery().use { rows ->
                        buildList { while (rows.next()) add(ExpenseReviewRef(rows.getLong("user_id"), rows.getLong("account_id"))) }
                    }
                }
        }
    }

    private suspend fun initializeLegacyAccounts() {
        val missing =
            db.tx {
                val jdbc = connection.connection as Connection
                jdbc
                    .prepareStatement(
                        """select a.user_id,a.id from expense_accounts a where not exists (
                   select 1 from expense_monthly_reviews r where r.user_id=a.user_id and r.account_id=a.id)
                   order by a.id limit ?""",
                    ).use { statement ->
                        statement.setInt(1, BATCH)
                        statement.executeQuery().use { rows ->
                            buildList { while (rows.next()) add(ExpenseReviewRef(rows.getLong("user_id"), rows.getLong("id"))) }
                        }
                    }
            }
        for (ref in missing) {
            db.atomic {
                if (users.lockUser(ref.owner) != null) {
                    val rows = ExpenseRows(connection.connection as Connection, ref.owner)
                    rows.account(ref.account)?.let { rows.insertReview(it) }
                }
            }
        }
    }

    override suspend fun deliver(
        ref: ExpenseReviewRef,
        at: Instant,
        send: suspend (Long, ExpenseAccount) -> NotifyResult,
    ) = db.atomic {
        val user = users.lockUser(ref.owner)
        if (user?.isSupported != true || user.status != UserStatus.ACTIVE || user.timezone == null) return@atomic
        val rows = ExpenseRows(connection.connection as Connection, ref.owner)
        val account = rows.account(ref.account)?.takeIf { it.isActive } ?: return@atomic
        val due =
            rows
                .query(
                    """select 1 from expense_monthly_reviews r join users u on u.id=r.user_id
                       where r.user_id=? and r.account_id=? and r.due_at<=? and r.delivered_at is null and r.answered_at is null
                       and (r.retry_after is null or r.retry_after<=? or u.updated_at>r.retry_after-interval '1 day')""",
                    ref.account,
                    at.toUtc(),
                    at.toUtc(),
                ) { true }
                .isNotEmpty()
        if (!due) return@atomic
        val result = send(user.chatId, account)
        if (result is NotifyResult.Failed) {
            if (result.permanent) {
                rows.update(
                    "update expense_monthly_reviews set retry_after=? where user_id=? and account_id=?",
                    at.plus(PERMANENT_RETRY).toUtc(),
                    ref.owner,
                    account.id,
                )
            }
            return@atomic
        }
        rows.update(
            "update expense_monthly_reviews set delivered_at=?,message_id=?,retry_after=null where user_id=? and account_id=?",
            at.toUtc(),
            (result as? NotifyResult.Sent)?.messageId,
            ref.owner,
            account.id,
        )
        Unit
    }

    override suspend fun pending(ref: ExpenseReviewRef): Boolean =
        db.atomic {
            users.lockUser(ref.owner).requireActiveProfile()
            val rows = ExpenseRows(connection.connection as Connection, ref.owner)
            rows.account(ref.account)?.isActive == true && rows.pending(ref.account)
        }

    override suspend fun keep(
        ref: ExpenseReviewRef,
        at: Instant,
    ): Boolean =
        db.atomic {
            users.lockUser(ref.owner).requireActiveProfile()
            val rows = ExpenseRows(connection.connection as Connection, ref.owner)
            val account = rows.account(ref.account)?.takeIf { it.isActive } ?: return@atomic false
            if (!rows.pending(ref.account)) return@atomic false
            rows.answerReview(account, at)
            rows.update("update expense_accounts set version=version+1 where user_id=? and id=?", ref.owner, ref.account)
            true
        }

    private fun ExpenseRows.pending(account: Long) =
        query(
            "select 1 from expense_monthly_reviews where user_id=? and account_id=? and message_id is not null and answered_at is null",
            account,
        ) { true }.isNotEmpty()

    private companion object {
        const val BATCH = 50
        val PERMANENT_RETRY: Duration = Duration.ofDays(1)
    }
}

internal fun ExpenseRows.insertReview(account: ExpenseAccount) {
    update(
        "insert into expense_monthly_reviews(user_id,account_id,due_at) values (?,?,?) on conflict do nothing",
        account.ownerId,
        account.id,
        expenseReviewDue(account).toUtc(),
    )
}

internal fun ExpenseRows.answerReview(
    account: ExpenseAccount,
    at: Instant,
) {
    update(
        """update expense_monthly_reviews set answered_at=? where user_id=? and account_id=?
           and message_id is not null and answered_at is null""",
        at.toUtc(),
        account.ownerId,
        account.id,
    )
}
