package theseus.agent.expense

private val splitWords =
    Regex(
        """(?iuU)\b(?:(?:только|лишь)\s+(?:на|за|для|я|он|она|мы)|себе|себя|ему|ей|лично|кроме|без|вдво[её]м|втро[её]м|""" +
            """на тех же|как прежде|как раньше|так же|как в прошлый раз|не ходил\p{L}*|не был\p{L}*|не участвовал\p{L}*)\b""",
    )

internal fun mentionsSplitRestriction(text: String): Boolean = splitWords.containsMatchIn(text) || recipientPhrase.containsMatchIn(text)

/** При сомнительном ограничении просим обоснование из текущей реплики до предпросмотра. */
internal fun ExpenseIntent.needsSplitEvidence(text: String): Boolean {
    if (action !in setOf("purchase", "add_person", "create")) return false
    val current = text.normalizedExpenseName()
    return purchases.any { it.unsupportedSplit(current) }
}

private fun PurchaseIntent.unsupportedSplit(text: String): Boolean {
    if (people.isNullOrEmpty() && except.isEmpty()) return false
    val quote = splitEvidence?.normalizedExpenseName()?.takeIf { it.isNotEmpty() }
    if (quote != null && !text.contains(quote)) return true
    val source = quote ?: text
    val speaker = explicitSpeaker.find(text)?.groupValues?.get(1)
    return !splitWords.containsMatchIn(source) && !hasRecipientReference(source, speaker)
}

private fun PurchaseIntent.hasRecipientReference(
    text: String,
    speaker: String?,
): Boolean {
    if (people.isNullOrEmpty()) return false
    val paidBy = payer?.splitReference(speaker)
    if (people.size == 1 && people.first().splitReference(speaker) == paidBy) return false
    if (recipientPhrase.containsMatchIn(text)) return true
    val words = text.split(Regex("""[^\p{L}-]+"""))
    return people.any { name ->
        val label = name.normalizedExpenseName()
        name.splitReference(speaker) != paidBy && !label.isSelf() && label in words
    }
}

private fun String.splitReference(speaker: String?) = if (isSelf() && speaker != null) speaker.trim() else normalizedExpenseName()

private val explicitSpeaker = Regex("""(?U)\bя\s*\(\s*([\p{L} -]+)\s*\)""")
private val recipientPhrase = Regex("""(?iuU)\b(?:за меня|за нас|за него|за нее|для|мы с|нам|на нас|на двоих|на троих)\b""")
