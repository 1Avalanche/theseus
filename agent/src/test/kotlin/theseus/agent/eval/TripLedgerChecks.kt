package theseus.agent.eval

import theseus.core.domain.expense.ExpenseLedger
import java.time.LocalDate

private data class ExpectedExpense(
    val payer: String,
    val rubles: Long,
    val recipients: List<String>,
    val day: Int = 21,
)

private val team = listOf("Настя", "Витя", "Ира")
private val cottage = listOf("Настя", "Маша", "Саша", "Оля")
private val coast = listOf("Настя", "Оля", "Олег")
private val kazan = listOf("Настя", "Лена", "Максим", "Дима")
private val petersburg = listOf("Настя", "Катя", "Сережа")

private fun expectedExpenses(
    name: String,
    step: Int,
) = when (name) {
    "Командировка" ->
        listOf(
            ExpectedExpense("Настя", 2100, team),
            ExpectedExpense("Витя", 3200, team),
            ExpectedExpense("Ира", 2005, team),
            ExpectedExpense("Настя", 600, team),
            ExpectedExpense("Витя", 1200, team.drop(1)),
        )
    "Дача" ->
        listOf(
            ExpectedExpense("Настя", 1000, cottage.take(2)),
            ExpectedExpense("Саша", 2100, cottage.take(3), 20),
            ExpectedExpense("Оля", 400, cottage),
            ExpectedExpense("Оля", 800, cottage),
        )
    "Сочи" ->
        listOf(
            ExpectedExpense("Олег", if (step >= 3) 1500 else 1200, coast.take(2)),
            ExpectedExpense("Олег", if (step >= 4) 600 else 900, coast),
            ExpectedExpense("Настя", 3000, coast),
        )
    "Казань" ->
        listOf(
            ExpectedExpense("Настя", 16000, kazan),
            ExpectedExpense("Максим", 3000, kazan.take(3)),
            ExpectedExpense("Лена", 2000, kazan),
            ExpectedExpense("Дима", 1200, listOf("Настя", "Дима")),
            ExpectedExpense("Настя", 800, kazan),
        )
    "Питер" ->
        listOf(
            ExpectedExpense("Катя", 4500, petersburg),
            ExpectedExpense("Сережа", 1800, petersburg),
            ExpectedExpense("Настя", 900, petersburg.take(2)),
        )
    else -> error(name)
}

/** Эталон по именам, независимо от порядка покупок в пакете и идентификаторов БД. */
internal fun ExpenseLedger.checkTripEntries(
    name: String,
    count: Int,
    step: Int,
    trip: String,
) {
    val names = participants.associate { it.id to it.name.replace('ё', 'е') }
    val balances = names.values.associateWith { 0L }.toMutableMap()
    tripCheck(purchases.size == count, "$name · ожидалось $count покупок, получено ${purchases.size}.")
    val expenses =
        if (trip == "Сочи: описание покупки") {
            listOf(ExpectedExpense("Саша", 3000, sochiDescriptionPeople))
        } else {
            expectedExpenses(name, step)
        }
    for (expected in expenses.take(count)) {
        val total = expected.rubles * 100
        val row =
            purchases.singleOrNull { it.totalKopecks == total && !it.voided }
                ?: throw TripCheck("$name · ожидалась покупка на ${expected.rubles} ₽.")
        val label = "$name · ${row.description}"
        tripCheck(names[row.payerId] == expected.payer, "$label · плательщик ${names[row.payerId]}, ожидался ${expected.payer}.")
        tripCheck(row.date == LocalDate.of(2026, 12, expected.day), "$label · неверная дата ${row.date}.")
        val actual = row.shares.associate { names[it.participantId] to it.kopecks }
        val size = expected.recipients.size
        val shares =
            expected.recipients
                .mapIndexed { i, recipient ->
                    recipient to (total / size + if (i < total % size) 1 else 0)
                }.toMap()
        tripCheck(actual == shares, "$label · доли в копейках $actual, ожидались $shares.")
        balances[expected.payer] = balances.getValue(expected.payer) + total
        shares.forEach { (recipient, amount) -> balances[recipient] = balances.getValue(recipient) - amount }
    }
    val repaid = name == "Казань" && (trip == "Питер" || step == 6)
    tripCheck(repayments.size == (if (repaid) 1 else 0), "$name · неверное число возвратов.")
    if (repaid) {
        balances["Максим"] = balances.getValue("Максим") + 200000
        balances["Настя"] = balances.getValue("Настя") - 200000
    }
    val actual = summarize().byParticipant.associate { names[it.participant.id] to it.balance }
    tripCheck(actual == balances, "$name · балансы в копейках $actual, ожидались $balances.")
}
