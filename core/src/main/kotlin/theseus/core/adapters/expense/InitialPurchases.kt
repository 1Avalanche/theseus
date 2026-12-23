package theseus.core.adapters.expense

import theseus.core.domain.expense.ExpenseAccount
import theseus.core.domain.expense.ExpenseLedger
import theseus.core.domain.expense.ExpenseParticipant
import java.time.Instant
import java.time.ZoneOffset

/** Даты вычислены агентом в зоне профиля. Пустой снимок нужен для расчёта долей. */
internal fun ExpenseRequest.newLedger(
    owner: Long,
    now: Instant,
) = ExpenseLedger(ExpenseAccount(0, owner, requireNotNull(name), ZoneOffset.UTC, now), emptyList())

internal fun ExpenseLedger.withProposedParticipants(request: ExpenseRequest): ExpenseLedger {
    val names = if (request.action == "add_person") request.names.ifEmpty { listOf(requireNotNull(request.name)) } else request.names
    require(names.isNotEmpty())
    val added =
        names.mapIndexed { index, name ->
            ExpenseParticipant(-1L - index, name.trim(), participants.size + index)
        }
    val owner =
        request.ownerPosition?.let {
            require(account.ownerParticipantId == null && it in added.indices)
            added[it].id
        }
    val proposed =
        if (request.includePreviousExpenses == true) includeParticipantsInHistory(added) else copy(participants = participants + added)
    return proposed.copy(account = account.copy(ownerParticipantId = owner ?: account.ownerParticipantId))
}

/** −1 соответствует первому новому участнику. Положительные ID относятся к прежнему составу. */
internal fun PurchaseInput.resolveParticipants(added: List<ExpenseParticipant>): PurchaseInput {
    fun resolve(id: Long): Long {
        if (id > 0) {
            require(added.none { it.id == id })
            return id
        }
        require(id in -added.size.toLong()..-1L)
        return added[-id.toInt() - 1].id
    }
    return copy(payer = resolve(payer), people = people.map(::resolve))
}
