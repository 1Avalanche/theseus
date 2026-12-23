package theseus.agent.eval

import theseus.core.domain.expense.ExpenseLedger

internal suspend fun TripDialogue.businessTrip() {
    save(
        "создай новый счет - Командировка. едут Настя, Витя, Ира\n" +
            "Настя заплатила за уборку - 2100\nВитя заплатил за пиво - 3200\nИра заплатила за такси - 2005",
    )
    ledger("Командировка", 7305, 3).sharesKopecks(243501, 243500, 243499)
    save("еще я (Настя) 600 за воду")
    ledger("Командировка", 7905, 4).sharesKopecks(263501, 263500, 263499)
    save("Витя 1200 обед, только на него и Иру")
    ledger("Командировка", 9105, 5).sharesKopecks(263501, 323500, 323499)
}

internal suspend fun TripDialogue.countryHouse() {
    save("заведи дачу. я и Маша. я 1000 продукты")
    ledger("Дача", 1000, 1)
    save("к нам еще Саша присоединился, добавь его в счет. он вчера 2100 за шашлык отдал", history = "Только новые")
    val afterJoin = ledger("Дача", 3100, 2)
    afterJoin.shares(1200, 1200, 700)
    val barbecue = afterJoin.purchases.singleOrNull { it.totalKopecks == 210000L }
    tripCheck(barbecue?.date.toString() == "2026-12-20", "Шашлык должен быть записан за вчера.")
    val question = say("еще добавь Олю, она купила уголь и 800 отдала за овощи")
    tripCheck(question.reply.text.contains("уголь", ignoreCase = true) && "?" in question.reply.text, "Ожидался вопрос о цене угля.")
    save("400", history = "Только новые")
    ledger("Дача", 4300, 4).shares(1500, 1500, 1000, 300)
}

internal suspend fun TripDialogue.sochi() {
    val card = save("создай счет Сочи, я Настя, Оля и Олег")
    ledger("Сочи", 0, 0)
    save("Олег 1200 пляж за меня и Олю, еще 900 шоколадки на всех")
    val initial = ledger("Сочи", 2100, 2)
    val report = click(card, "По участникам")
    val beach = initial.purchases.single { it.totalKopecks == 120_000L }
    val chocolates = initial.purchases.single { it.totalKopecks == 90_000L }
    val ids = initial.participants.associate { it.name to it.id }
    tripCheck(
        beach.shares.map { it.participantId }.toSet() == setOf(ids.getValue("Настя"), ids.getValue("Оля")) &&
            chocolates.shares.map { it.participantId }.toSet() == ids.values.toSet(),
        "У покупок неверные получатели.",
    )
    tripCheck("За: Настя, Оля" in report.reply.text && "Оплачено: 2 100 ₽" in report.reply.text, "В отчёте нет данных по покупкам Олега.")
    save("ой за пляж было 1500", report)
    ledger("Сочи", 2400, 2)
    save("и шоколадки 600 на самом деле", report)
    ledger("Сочи", 2100, 2)
    save("я 3000 за экскурсию")
    val final = ledger("Сочи", 5100, 3)
    final.shares(1950, 1950, 1200)
    val paid = final.summarize().byParticipant.associate { it.participant.name to it.paid }
    tripCheck(paid == mapOf("Олег" to 210000L, "Настя" to 300000L, "Оля" to 0L), "Неверные плательщики в Сочи.")
}

internal val sochiDescriptionPeople = listOf("Настя", "Дима", "Катя", "Маша", "Саша")

internal suspend fun TripDialogue.sochiDescription() {
    seedAccount("Сочи", sochiDescriptionPeople)
    val question = say("Сочи - Саша оплатил 3000")
    tripCheck(question.reply.text == "За что заплатили?" && question.reply.buttons.isEmpty(), "Ожидался вопрос об описании покупки.")
    ledger("Сочи", 0, 0)

    val card = answerWithoutModel("За ресторан")
    tripCheck(
        listOf("Сочи", "ресторан", "3 000 ₽", "Саша").all { it in card.reply.text },
        "В карточке ожидались счёт «Сочи», описание «ресторан», 3 000 ₽ и плательщик Саша.",
    )
    ledger("Сочи", 0, 0)
    click(card, "Сохранить")
    val saved = ledger("Сочи", 3000, 1)
    tripCheck(saved.purchases.single().description == "ресторан", "Описание в БД должно совпадать с ответом на уточнение.")
}

internal suspend fun TripDialogue.kazan() {
    val card = save("новый счет Казань. создай плиз, нас четверо - я, Лена, Максим и Дима")
    ledger("Казань", 0, 0)
    save("я за квартиру 16000")
    ledger("Казань", 16000, 1)
    save("Максим 3000 бар, Дима с нами не ходил")
    ledger("Казань", 19000, 2)
    save("Лена оплатила музей по 500 с человека")
    ledger("Казань", 21000, 3)
    save("Дима за такси 1200, ехали только мы с ним")
    ledger("Казань", 22200, 4).shares(6100, 5500, 5500, 5100)
    save("Максим мне уже перевел 2000")
    val state = ledger("Казань", 22200, 4)
    val payment = state.repayments.singleOrNull()
    val people = state.participants.associate { it.name to it.id }
    tripCheck(
        payment?.kopecks == 200000L && payment.fromId == people["Максим"] && payment.toId == people["Настя"],
        "Ожидался перевод 2 000 ₽ от Максима Насте.",
    )
    val final = click(card, "Финальный подсчёт")
    tripCheck(listOf("3 500", "500", "3 900").all { it in final.reply.text }, "Суммы в финальном подсчёте отличаются.")
}

internal suspend fun TripDialogue.petersburg() {
    seedKazan()
    val card = save("создай еще счет Питер. я, Катя и Сережа")
    ledger("Питер", 0, 0)
    save("в питер запиши Катя 4500 за поезд")
    ledger("Питер", 4500, 1)
    val reminder = confirmReminder(say("напомни завтра в 10 купить билеты обратно"))
    reminderTime("2026-12-22T10:00")
    save("Сережа еще 1800 за завтрак в Питере")
    ledger("Питер", 6300, 2)
    save("а в Казань я забыла добавить парковку 800")
    ledger("Казань", 23000, 5)
    save("я 900 сувениры только для нас с Катей", card)
    ledger("Питер", 7200, 3).shares(2550, 2550, 2100)
    confirmReminder(say("перенеси на 12", reminder))
    reminderTime("2026-12-22T12:00")
    val viewed = say("покажи расходы по Питеру")
    tripCheck("Питер" in viewed.reply.text && "7 200" in viewed.reply.text, "Отчёт не показывает Питер и сумму 7 200 ₽.")
}

private suspend fun TripDialogue.confirmReminder(message: TripMessage): TripMessage {
    val confirm =
        message.reply.buttons
            .flatten()
            .singleOrNull { it.data.startsWith("rem:yes:") }
    return if (confirm == null) message else click(message, confirm.text)
}

private fun ExpenseLedger.shares(vararg rubles: Long) = sharesKopecks(*rubles.map { it * 100 }.toLongArray())

private fun ExpenseLedger.sharesKopecks(vararg kopecks: Long) {
    val actual = summarize().byParticipant.map { it.share }
    tripCheck(actual == kopecks.toList(), "Доли ожидались ${kopecks.map { it / 100.0 }} ₽. Получено ${actual.map { it / 100.0 }} ₽.")
}
