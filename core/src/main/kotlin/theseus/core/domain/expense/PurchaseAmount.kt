package theseus.core.domain.expense

private val rubleAmount = Regex("""([0-9]+|[0-9]{1,3}(?:[ \u00A0\u202F][0-9]{3})+)(?:[,.]([0-9]{1,2}))?""")

enum class AmountBasis {
    TOTAL,
    PER_PARTICIPANT,
}

/** Исходная сумма из карточки. Способ ввода сохраняется для пересчёта при смене состава покупки. */
data class PurchaseAmount(
    val kopecks: Long,
    val basis: AmountBasis,
) {
    init {
        require(kopecks > 0)
    }

    fun totalFor(participantCount: Int): Long {
        require(participantCount > 0)
        return when (basis) {
            AmountBasis.TOTAL -> kopecks
            AmountBasis.PER_PARTICIPANT -> Math.multiplyExact(kopecks, participantCount.toLong())
        }
    }
}

/** Разбирает положительную сумму в рублях. Некорректная запись, дробная копейка и переполнение дают null. */
fun parseRubles(input: String): Long? {
    val match = rubleAmount.matchEntire(input.trim()) ?: return null
    val rubles = match.groupValues[1].filter { it in '0'..'9' }.trimStart('0')
    val fractional = match.groupValues[2].padEnd(2, '0')
    return (rubles + fractional).toLongOrNull()?.takeIf { it > 0 }
}

/** Остаток получают первые участники в постоянном порядке добавления. */
fun allocateShares(
    amount: PurchaseAmount,
    participants: Collection<ExpenseParticipant>,
): List<ExpenseShare> {
    require(participants.map { it.id }.toSet().size == participants.size)
    require(participants.map { it.position }.toSet().size == participants.size)
    val total = amount.totalFor(participants.size)
    val quotient = total / participants.size
    val remainder = total % participants.size
    return participants.sortedBy { it.position }.mapIndexed { index, participant ->
        ExpenseShare(participant.id, quotient + if (index < remainder) 1 else 0)
    }
}
