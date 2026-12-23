package theseus.core.adapters.db

import theseus.core.application.ExpenseArchivePosition
import theseus.core.application.ExpenseDeletionScope
import theseus.core.application.ExpenseDialogAccount
import theseus.core.application.ExpenseRepository
import theseus.core.application.ExpenseRevision
import theseus.core.application.ExpenseSelection
import theseus.core.application.NewExpenseAccount
import theseus.core.application.NewExpensePurchase
import theseus.core.application.NewExpenseRepayment
import theseus.core.application.requireActiveProfile
import theseus.core.domain.DomainException
import theseus.core.domain.ErrorCode
import theseus.core.domain.expense.ExpenseAccount
import theseus.core.domain.expense.ExpenseCategory
import theseus.core.domain.expense.ExpenseLedger
import theseus.core.domain.expense.ExpenseParticipant
import theseus.core.domain.expense.ExpensePurchase
import theseus.core.domain.expense.ExpenseRepayment
import theseus.core.domain.expense.MAX_ACTIVE_EXPENSE_ACCOUNTS
import theseus.core.domain.expense.MAX_EXPENSE_PARTICIPANTS
import theseus.core.domain.expense.allocateShares
import theseus.core.domain.user.User
import java.sql.Connection
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.Locale

/** Все операции счёта используют ту же блокировку строки пользователя, что отзыв доступа и удаление. */
@Suppress("TooManyFunctions") // Операции одного репозитория общих расходов.
class ExposedExpenseRepository(
    private val db: CoreDatabase,
    private val clock: Clock = Clock.systemUTC(),
) : ExpenseRepository {
    private val users = ExposedUserRepository(db)

    override suspend fun create(
        ownerId: Long,
        draft: NewExpenseAccount,
        now: Instant,
    ): ExpenseLedger =
        withOwner(ownerId) { owner ->
            validate(
                draft.name.isNotBlank() &&
                    draft.participants.none { it.isBlank() } &&
                    (draft.ownerPosition == null || draft.ownerPosition in draft.participants.indices),
            )
            ensureRoom(draft.participants.size <= MAX_EXPENSE_PARTICIPANTS, MAX_EXPENSE_PARTICIPANTS)
            requireActiveAccountRoom()
            val created =
                query(
                    "insert into expense_accounts(user_id,name,timezone,created_at) values (?,?,?,?) returning *",
                    draft.name.trim(),
                    checkNotNull(owner.timezone).id,
                    now.truncatedTo(ChronoUnit.MICROS).toUtc(),
                    read = ResultSet::expenseAccount,
                ).single()
            val members = draft.participants.mapIndexed { position, name -> insertParticipant(created.id, name, position) }
            val ownerParticipant = draft.ownerPosition?.let { members[it].id }
            if (ownerParticipant != null) {
                update("update expense_accounts set owner_participant_id=? where user_id=? and id=?", ownerParticipant, ownerId, created.id)
            }
            insertReview(created)
            ExpenseLedger(created.copy(ownerParticipantId = ownerParticipant), members)
        }

    override suspend fun find(
        ownerId: Long,
        accountId: Long,
    ): ExpenseLedger? = withOwner(ownerId) { account(accountId)?.let(::ledger) }

    override suspend fun listActive(ownerId: Long): List<ExpenseAccount> =
        withOwner(ownerId) {
            query(
                "select * from expense_accounts where user_id=? and archived_at is null order by id",
                read = ResultSet::expenseAccount,
            )
        }

    override suspend fun dialogContext(ownerId: Long): List<ExpenseDialogAccount> =
        withOwner(ownerId) {
            query(
                "select * from expense_accounts where user_id=? and archived_at is null order by id",
                read = ResultSet::expenseAccount,
            ).map { account ->
                val members = participants(account.id)
                val categories =
                    query(
                        "select name from expense_categories where user_id=? and account_id=? order by id",
                        account.id,
                    ) { getString("name") }
                ExpenseDialogAccount(
                    account.name,
                    categories,
                    members.filter { it.active }.map { it.name },
                    members.find { it.id == account.ownerParticipantId }?.name,
                )
            }
        }

    override suspend fun listArchive(
        ownerId: Long,
        before: ExpenseArchivePosition?,
        limit: Int,
    ): List<ExpenseAccount> =
        withOwner(ownerId) {
            validate(limit > 0)
            val select = "select * from expense_accounts where user_id=? and archived_at is not null"
            val order = "order by archived_at desc,id desc limit ?"
            if (before == null) {
                query("$select $order", limit, read = ResultSet::expenseAccount)
            } else {
                query(
                    "$select and (archived_at,id)<(?,?) $order",
                    before.archivedAt.toUtc(),
                    before.accountId,
                    limit,
                    read = ResultSet::expenseAccount,
                )
            }
        }

    override suspend fun addParticipants(
        ownerId: Long,
        revision: ExpenseRevision,
        names: List<String>,
        ownerPosition: Int?,
        includePreviousExpenses: Boolean?,
    ): List<ExpenseParticipant> =
        withAccount(ownerId, revision) { account ->
            validate(names.isNotEmpty() && names.none { it.isBlank() })
            validate(ownerPosition == null || (ownerPosition in names.indices && account.ownerParticipantId == null))
            val before = if (includePreviousExpenses == true) ledger(account) else null
            val nextPosition = (participants(account.id).lastOrNull()?.position ?: -1) + 1
            ensureRoom(names.size <= MAX_EXPENSE_PARTICIPANTS - nextPosition, MAX_EXPENSE_PARTICIPANTS)
            val addedAt = clock.instant()
            val since = if (includePreviousExpenses == false) LocalDate.ofInstant(addedAt, account.zone) else null
            val added = names.mapIndexed { index, name -> insertParticipant(account.id, name, nextPosition + index, since) }
            before
                ?.includeParticipantsInHistory(added)
                ?.purchases
                ?.filterNot { it.voided }
                ?.forEach { replacePurchase(account, it, replaceShares = true) }
            if (ownerPosition != null) {
                update(
                    "update expense_accounts set owner_participant_id=? where user_id=? and id=?",
                    added[ownerPosition].id,
                    ownerId,
                    account.id,
                )
            }
            saveMembersChanged(account, addedAt)
            added
        }

    override suspend fun setParticipantActive(
        ownerId: Long,
        revision: ExpenseRevision,
        participantId: Long,
        active: Boolean,
    ): ExpenseParticipant =
        withAccount(ownerId, revision) { account ->
            val member = participants(account.id).firstOrNull { it.id == participantId } ?: throw DomainException(ErrorCode.NOT_FOUND)
            if (member.active != active) {
                update(
                    "update expense_participants set active=? where user_id=? and account_id=? and id=?",
                    active,
                    ownerId,
                    account.id,
                    member.id,
                )
                saveMembersChanged(account)
            }
            member.copy(active = active)
        }

    override suspend fun addCategory(
        ownerId: Long,
        revision: ExpenseRevision,
        name: String,
    ): ExpenseCategory =
        withAccount(ownerId, revision) { account ->
            val (category, inserted) = category(account.id, name)
            if (inserted) saveState(account.nextVersion())
            category
        }

    override suspend fun identifyOwner(
        ownerId: Long,
        revision: ExpenseRevision,
        participant: Long,
    ) {
        withAccount(ownerId, revision) { account ->
            if (participants(account.id).none { it.id == participant }) throw DomainException(ErrorCode.NOT_FOUND)
            if (account.ownerParticipantId != participant) {
                update("update expense_accounts set owner_participant_id=? where user_id=? and id=?", participant, ownerId, account.id)
                saveState(account.nextVersion())
            }
        }
    }

    override suspend fun categorize(
        ownerId: Long,
        revision: ExpenseRevision,
        purchases: List<Long>,
        name: String,
    ) {
        withAccount(ownerId, revision) { account ->
            val ids = purchases.toSet()
            validate(ids.isNotEmpty() && ids.size == purchases.size)
            val entries = ledger(account).purchases.filter { it.id in ids && !it.voided }
            if (entries.size != ids.size) throw DomainException(ErrorCode.NOT_FOUND)
            val (category, inserted) = category(account.id, name)
            val changed = entries.filter { it.categoryId != category.id }
            changed.forEach {
                update(
                    "update expense_purchases set category_id=? where user_id=? and account_id=? and id=?",
                    category.id,
                    ownerId,
                    account.id,
                    it.id,
                )
            }
            if (inserted || changed.isNotEmpty()) saveState(account.nextVersion())
        }
    }

    private fun ExpenseRows.category(
        account: Long,
        name: String,
    ): Pair<ExpenseCategory, Boolean> {
        validate(name.isNotBlank())
        val trimmed = name.trim()
        val normalized = trimmed.lowercase(Locale.ROOT).replace('ё', 'е')
        val inserted =
            query(
                """insert into expense_categories(user_id,account_id,name,normalized_name) values (?,?,?,?)
               on conflict (user_id,account_id,normalized_name) do nothing returning id""",
                account,
                trimmed,
                normalized,
            ) { ExpenseCategory(getLong("id"), trimmed) }.singleOrNull()
        if (inserted != null) return inserted to true
        val existing =
            query(
                "select id,name from expense_categories where user_id=? and account_id=? and normalized_name=?",
                account,
                normalized,
            ) { ExpenseCategory(getLong("id"), getString("name")) }.single()
        return existing to false
    }

    override suspend fun addPurchases(
        ownerId: Long,
        revision: ExpenseRevision,
        drafts: List<NewExpensePurchase>,
    ): List<ExpensePurchase> =
        withAccount(ownerId, revision) { account ->
            validate(drafts.isNotEmpty())
            val ledger = ledger(account)
            val people = ledger.participants.associateBy { it.id }
            val categories = ledger.categories.map { it.id }.toSet()
            val saved =
                checkedMoney {
                    drafts
                        .map { draft ->
                            insertPurchase(account, draft, people, categories)
                        }.also { ledger.copy(purchases = ledger.purchases + it).summarize() }
                }
            saveState(account.nextVersion())
            saved
        }

    override suspend fun addRepayment(
        ownerId: Long,
        revision: ExpenseRevision,
        draft: NewExpenseRepayment,
    ): ExpenseRepayment =
        withAccount(ownerId, revision) { account ->
            val ledger = ledger(account)
            val ids = ledger.participants.map { it.id }.toSet()
            validate(draft.fromId in ids && draft.toId in ids && draft.fromId != draft.toId && draft.kopecks > 0)
            val id =
                query(
                    """insert into expense_repayments(user_id,account_id,occurred_on,from_id,to_id,kopecks)
                       values (?,?,?,?,?,?) returning id""",
                    account.id,
                    draft.date,
                    draft.fromId,
                    draft.toId,
                    draft.kopecks,
                ) { getLong("id") }.single()
            val repayment = ExpenseRepayment(id, draft.date, draft.fromId, draft.toId, draft.kopecks)
            checkedMoney { ledger.copy(repayments = ledger.repayments + repayment).summarize() }
            saveState(account.nextVersion())
            repayment
        }

    override suspend fun archive(
        ownerId: Long,
        revision: ExpenseRevision,
        now: Instant,
    ): ExpenseAccount =
        withAccount(ownerId, revision) { account ->
            val archivedAt = now.truncatedTo(ChronoUnit.MICROS)
            validate(archivedAt >= account.createdAt)
            account.archive(archivedAt).also {
                answerReview(account, archivedAt)
                saveState(it)
            }
        }

    override suspend fun nameParticipant(
        ownerId: Long,
        revision: ExpenseRevision,
        id: Long,
        name: String,
    ): ExpenseParticipant =
        withAccount(ownerId, revision) { account ->
            validate(name.isNotBlank())
            val member = participants(account.id).firstOrNull { it.id == id } ?: throw DomainException(ErrorCode.NOT_FOUND)
            val updated = member.copy(name = name.trim())
            if (updated != member) {
                update(
                    "update expense_participants set name=? where user_id=? and account_id=? and id=?",
                    updated.name,
                    ownerId,
                    account.id,
                    id,
                )
                saveState(account.nextVersion())
            }
            updated
        }

    override suspend fun editPurchase(
        ownerId: Long,
        revision: ExpenseRevision,
        id: Long,
        draft: NewExpensePurchase?,
    ): ExpensePurchase =
        withAccount(ownerId, revision) { account ->
            val ledger = ledger(account)
            val old = ledger.purchases.firstOrNull { it.id == id } ?: throw DomainException(ErrorCode.NOT_FOUND)
            val edited = checkedMoney { old.edited(draft, ledger) }
            if (edited != old) {
                checkedMoney { ledger.copy(purchases = ledger.purchases.map { if (it.id == id) edited else it }).summarize() }
                replacePurchase(account, edited, old.shares != edited.shares)
                saveState(account.nextVersion())
            }
            edited
        }

    override suspend fun editRepayment(
        ownerId: Long,
        revision: ExpenseRevision,
        id: Long,
        draft: NewExpenseRepayment?,
    ): ExpenseRepayment =
        withAccount(ownerId, revision) { account ->
            val ledger = ledger(account)
            val old = ledger.repayments.firstOrNull { it.id == id } ?: throw DomainException(ErrorCode.NOT_FOUND)
            val edited = old.edited(draft, ledger)
            if (edited != old) {
                checkedMoney { ledger.copy(repayments = ledger.repayments.map { if (it.id == id) edited else it }).summarize() }
                update(
                    """update expense_repayments set occurred_on=?,from_id=?,to_id=?,kopecks=?,voided=?
                       where user_id=? and account_id=? and id=?""",
                    edited.date,
                    edited.fromId,
                    edited.toId,
                    edited.kopecks,
                    edited.voided,
                    ownerId,
                    account.id,
                    id,
                )
                saveState(account.nextVersion())
            }
            edited
        }

    override suspend fun reopen(
        ownerId: Long,
        revision: ExpenseRevision,
    ): ExpenseAccount =
        withAccount(ownerId, revision, active = false) { account ->
            account.reopen(requireActiveAccountRoom()).also { saveState(it) }
        }

    override suspend fun delete(
        ownerId: Long,
        revision: ExpenseRevision,
    ) {
        withOwner(ownerId) {
            val account = account(revision.accountId) ?: throw DomainException(ErrorCode.NOT_FOUND)
            if (account.version != revision.version) throw DomainException(ErrorCode.CONFIRMATION_STALE)
            erase(ownerId, account.id)
        }
    }

    override suspend fun deletionSelection(
        ownerId: Long,
        scope: ExpenseDeletionScope,
    ): ExpenseSelection = withOwner(ownerId) { selection(ownerId, scope) }

    override suspend fun deleteSelection(
        ownerId: Long,
        scope: ExpenseDeletionScope,
        fingerprint: String,
    ): Int =
        withOwner(ownerId) {
            val selection = selection(ownerId, scope)
            if (selection.fingerprint != fingerprint || selection.accounts.isEmpty()) {
                throw DomainException(ErrorCode.CONFIRMATION_STALE)
            }
            selection.accounts.forEach { erase(ownerId, it.id) }
            selection.accounts.size
        }

    private fun ExpenseRows.selection(
        ownerId: Long,
        scope: ExpenseDeletionScope,
    ): ExpenseSelection {
        val filter = if (scope == ExpenseDeletionScope.ARCHIVE) " and archived_at is not null" else ""
        val accounts = query("select * from expense_accounts where user_id=?$filter", read = ResultSet::expenseAccount)
        return ExpenseSelection.of(ownerId, scope, accounts)
    }

    private fun ExpenseRows.erase(
        ownerId: Long,
        id: Long,
    ) {
        check(update("delete from expense_accounts where user_id=? and id=?", ownerId, id) == 1)
        // Старые снимки исчезают, а их UUID остаются заблокированными.
        update(
            """with removed as (
                   delete from operation_results where user_id=? and
                   case when operation like 'POST /expenses/%'
                       then (result->>'body')::jsonb #>> '{account,id}' = ?
                       else false end
                   returning id
               )
               insert into erased_operations(id) select id from removed on conflict do nothing""",
            ownerId,
            id.toString(),
        )
    }

    private suspend fun <T> withOwner(
        ownerId: Long,
        block: ExpenseRows.(User) -> T,
    ): T =
        db.atomic {
            val owner = users.lockUser(ownerId).requireActiveProfile()
            ExpenseRows(connection.connection as Connection, ownerId).block(owner)
        }

    private suspend fun <T> withAccount(
        ownerId: Long,
        revision: ExpenseRevision,
        active: Boolean = true,
        block: ExpenseRows.(ExpenseAccount) -> T,
    ): T =
        withOwner(ownerId) {
            val account = account(revision.accountId) ?: throw DomainException(ErrorCode.NOT_FOUND)
            if (account.version != revision.version) throw DomainException(ErrorCode.CONFIRMATION_STALE)
            if (account.isActive != active) throw DomainException(ErrorCode.INVALID_STATE)
            block(account)
        }

    private fun ExpenseRows.requireActiveAccountRoom(): Int {
        val count = query("select count(*) from expense_accounts where user_id=? and archived_at is null") { getInt(1) }.single()
        ensureRoom(count < MAX_ACTIVE_EXPENSE_ACCOUNTS, MAX_ACTIVE_EXPENSE_ACCOUNTS)
        return count
    }

    private fun ExpenseRows.saveState(account: ExpenseAccount) {
        check(
            update(
                "update expense_accounts set archived_at=?,version=? where user_id=? and id=?",
                account.archivedAt?.toUtc(),
                account.version,
                account.ownerId,
                account.id,
            ) == 1,
        )
    }

    private fun ExpenseRows.saveMembersChanged(
        account: ExpenseAccount,
        changedAt: Instant = clock.instant(),
    ) {
        update(
            "update expense_accounts set members_changed_at=?,version=? where user_id=? and id=?",
            changedAt.truncatedTo(ChronoUnit.MICROS).toUtc(),
            Math.incrementExact(account.version),
            account.ownerId,
            account.id,
        )
    }

    private fun ExpenseRows.insertParticipant(
        accountId: Long,
        name: String,
        position: Int,
        newExpensesSince: LocalDate? = null,
    ): ExpenseParticipant =
        query(
            """insert into expense_participants(user_id,account_id,name,position,new_expenses_since)
               values (?,?,?,?,?) returning *""",
            accountId,
            name.trim(),
            position,
            newExpensesSince,
            read = ResultSet::expenseParticipant,
        ).single()

    private fun ExpenseRows.insertPurchase(
        account: ExpenseAccount,
        draft: NewExpensePurchase,
        people: Map<Long, ExpenseParticipant>,
        categories: Set<Long>,
    ): ExpensePurchase {
        val shares = draft.shares(people, categories)
        val id =
            query(
                """insert into expense_purchases(user_id,account_id,occurred_on,description,payer_id,category_id,amount_basis,amount_kopecks)
                   values (?,?,?,?,?,?,?,?) returning id""",
                account.id,
                draft.date,
                draft.description,
                draft.payerId,
                draft.categoryId,
                draft.amount.basis.name,
                draft.amount.kopecks,
            ) { getLong("id") }.single()
        return ExpensePurchase(id, draft.date, draft.description, draft.payerId, draft.amount, shares, draft.categoryId)
            .also { insertShares(account, it) }
    }

    private fun ExpenseRows.replacePurchase(
        account: ExpenseAccount,
        purchase: ExpensePurchase,
        replaceShares: Boolean,
    ) {
        update(
            """update expense_purchases set occurred_on=?,description=?,payer_id=?,category_id=?,amount_basis=?,amount_kopecks=?,voided=?
               where user_id=? and account_id=? and id=?""",
            purchase.date,
            purchase.description,
            purchase.payerId,
            purchase.categoryId,
            purchase.amount.basis.name,
            purchase.amount.kopecks,
            purchase.voided,
            account.ownerId,
            account.id,
            purchase.id,
        )
        if (replaceShares) {
            update(
                "delete from expense_shares where user_id=? and account_id=? and purchase_id=?",
                account.ownerId,
                account.id,
                purchase.id,
            )
            insertShares(account, purchase)
        }
    }

    private fun ExpenseRows.insertShares(
        account: ExpenseAccount,
        purchase: ExpensePurchase,
    ) {
        purchase.shares.forEach { share ->
            update(
                "insert into expense_shares(user_id,account_id,purchase_id,participant_id,kopecks) values (?,?,?,?,?)",
                account.ownerId,
                account.id,
                purchase.id,
                share.participantId,
                share.kopecks,
            )
        }
    }
}

private fun NewExpensePurchase.shares(
    people: Map<Long, ExpenseParticipant>,
    categories: Set<Long>,
): List<theseus.core.domain.expense.ExpenseShare> {
    validate(description.isNotBlank() && payerId in people)
    validate(categoryId == null || categoryId in categories)
    val participants = participantIds.map { id -> people[id] ?: throw DomainException(ErrorCode.INVALID_ARGUMENTS) }
    validate(participants.isNotEmpty() && participantIds.distinct().size == participants.size)
    return allocateShares(amount, participants)
}

private fun ExpensePurchase.edited(
    draft: NewExpensePurchase?,
    ledger: ExpenseLedger,
): ExpensePurchase {
    if (draft == null) return copy(voided = true)
    if (voided) throw DomainException(ErrorCode.INVALID_STATE)
    val calculated = draft.shares(ledger.participants.associateBy { it.id }, ledger.categories.map { it.id }.toSet())
    val updatedShares =
        if (amount == draft.amount && calculated.map { it.participantId } == shares.map { it.participantId }) {
            shares
        } else {
            calculated
        }
    return copy(
        date = draft.date,
        description = draft.description,
        payerId = draft.payerId,
        amount = draft.amount,
        shares = updatedShares,
        categoryId = draft.categoryId,
    )
}

private fun ExpenseRepayment.edited(
    draft: NewExpenseRepayment?,
    ledger: ExpenseLedger,
): ExpenseRepayment {
    if (draft == null) return copy(voided = true)
    if (voided) throw DomainException(ErrorCode.INVALID_STATE)
    val people = ledger.participants.map { it.id }.toSet()
    validate(draft.fromId in people && draft.toId in people && draft.fromId != draft.toId && draft.kopecks > 0)
    return copy(date = draft.date, fromId = draft.fromId, toId = draft.toId, kopecks = draft.kopecks)
}

private fun ExpenseAccount.nextVersion(): ExpenseAccount = copy(version = Math.incrementExact(version))

private fun validate(valid: Boolean) {
    if (!valid) throw DomainException(ErrorCode.INVALID_ARGUMENTS)
}

private fun ensureRoom(
    valid: Boolean,
    limit: Int,
) {
    if (!valid) throw DomainException(ErrorCode.INVALID_ARGUMENTS, mapOf("limit" to limit.toString()))
}

private inline fun <T> checkedMoney(block: () -> T): T =
    try {
        block()
    } catch (error: ArithmeticException) {
        throw DomainException(ErrorCode.INVALID_ARGUMENTS, cause = error)
    }
