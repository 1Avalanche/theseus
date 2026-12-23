package theseus.core.adapters.db

import theseus.core.domain.expense.AmountBasis
import theseus.core.domain.expense.ExpenseAccount
import theseus.core.domain.expense.ExpenseCategory
import theseus.core.domain.expense.ExpenseLedger
import theseus.core.domain.expense.ExpenseParticipant
import theseus.core.domain.expense.ExpensePurchase
import theseus.core.domain.expense.ExpenseRepayment
import theseus.core.domain.expense.ExpenseShare
import theseus.core.domain.expense.PurchaseAmount
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

/** Запросы чтения и INSERT с RETURNING получают владельца первым параметром. */
internal class ExpenseRows(
    private val jdbc: Connection,
    private val ownerId: Long,
) {
    fun <T> query(
        sql: String,
        vararg arguments: Any?,
        read: ResultSet.() -> T,
    ): List<T> =
        jdbc.prepareStatement(sql).use { statement ->
            statement.bind(arguments)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.read()) }
            }
        }

    fun update(
        sql: String,
        vararg arguments: Any?,
    ): Int =
        jdbc.prepareStatement(sql).use { statement ->
            arguments.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }

    private fun PreparedStatement.bind(arguments: Array<out Any?>) {
        setLong(1, ownerId)
        arguments.forEachIndexed { index, value -> setObject(index + 2, value) }
    }

    fun account(id: Long): ExpenseAccount? =
        query("select * from expense_accounts where user_id=? and id=?", id, read = ResultSet::expenseAccount).singleOrNull()

    fun participants(accountId: Long): List<ExpenseParticipant> =
        query(
            "select * from expense_participants where user_id=? and account_id=? order by position",
            accountId,
            read = ResultSet::expenseParticipant,
        )

    fun ledger(account: ExpenseAccount): ExpenseLedger {
        val shares =
            query(
                """select s.purchase_id,s.participant_id,s.kopecks
                   from expense_shares s join expense_participants p using (user_id,account_id)
                   where s.user_id=? and s.account_id=? and p.id=s.participant_id order by s.purchase_id,p.position""",
                account.id,
            ) {
                getLong("purchase_id") to ExpenseShare(getLong("participant_id"), getLong("kopecks"))
            }.groupBy({ it.first }, { it.second })
        return ExpenseLedger(
            account = account,
            participants = participants(account.id),
            categories =
                query("select * from expense_categories where user_id=? and account_id=? order by id", account.id) {
                    ExpenseCategory(getLong("id"), getString("name"))
                },
            purchases =
                query(
                    "select * from expense_purchases where user_id=? and account_id=? order by occurred_on desc,id desc",
                    account.id,
                ) {
                    val id = getLong("id")
                    ExpensePurchase(
                        id = id,
                        date = getObject("occurred_on", LocalDate::class.java),
                        description = getString("description"),
                        payerId = getLong("payer_id"),
                        amount = PurchaseAmount(getLong("amount_kopecks"), AmountBasis.valueOf(getString("amount_basis"))),
                        shares = shares.getValue(id),
                        categoryId = getObject("category_id", Long::class.javaObjectType),
                        voided = getBoolean("voided"),
                    )
                },
            repayments =
                query(
                    "select * from expense_repayments where user_id=? and account_id=? order by occurred_on desc,id desc",
                    account.id,
                ) {
                    ExpenseRepayment(
                        id = getLong("id"),
                        date = getObject("occurred_on", LocalDate::class.java),
                        fromId = getLong("from_id"),
                        toId = getLong("to_id"),
                        kopecks = getLong("kopecks"),
                        voided = getBoolean("voided"),
                    )
                },
        )
    }
}

internal fun ResultSet.expenseAccount(): ExpenseAccount =
    ExpenseAccount(
        id = getLong("id"),
        ownerId = getLong("user_id"),
        name = getString("name"),
        zone = ZoneId.of(getString("timezone")),
        createdAt = getObject("created_at", OffsetDateTime::class.java).toInstant(),
        ownerParticipantId = getObject("owner_participant_id", Long::class.javaObjectType),
        archivedAt = getObject("archived_at", OffsetDateTime::class.java)?.toInstant(),
        version = getLong("version"),
        membersChangedAt = getObject("members_changed_at", OffsetDateTime::class.java)?.toInstant(),
    )

internal fun ResultSet.expenseParticipant(): ExpenseParticipant =
    ExpenseParticipant(
        id = getLong("id"),
        name = getString("name"),
        position = getInt("position"),
        active = getBoolean("active"),
        newExpensesSince = getObject("new_expenses_since", LocalDate::class.java),
    )
