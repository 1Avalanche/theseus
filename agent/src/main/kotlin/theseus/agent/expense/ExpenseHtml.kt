package theseus.agent.expense

import theseus.agent.telegram.telegramChunks

private val markup = Regex("<[^>]+>")
private val entities = Regex("&(?:amp|lt|gt|#123|#125);")
private val tokens = Regex("<[^>]+>|&[^;]+;|[^<&]+")
private const val PAGE_LIMIT = 4000
private const val HTML_BYTES = 24000

internal fun escapeExpenseHtml(value: String): String =
    buildString {
        for (char in value) {
            append(
                when (char) {
                    '&' -> "&amp;"
                    '<' -> "&lt;"
                    '>' -> "&gt;"
                    '{' -> "&#123;"
                    '}' -> "&#125;"
                    else -> char
                },
            )
        }
    }

internal fun plainExpenseHtml(html: String): String =
    entities.replace(markup.replace(html, "")) {
        when (it.value) {
            "&amp;" -> "&"
            "&lt;" -> "<"
            "&gt;" -> ">"
            "&#123;" -> "{"
            else -> "}"
        }
    }

/** Страницы сохраняют блок целиком, если он помещается. Длинный блок продолжается с той же разметкой. */
internal fun expensePages(
    blocks: List<String>,
    separator: String = "\n\n",
    limit: Int = PAGE_LIMIT,
): List<String> = expenseBlockPages(blocks.map { ExpenseBlock(it) }, separator, limit).map { it.html }

internal data class ExpenseBlock(
    val html: String,
    val numbers: Set<Int> = emptySet(),
)

internal fun expenseBlockPages(
    blocks: List<ExpenseBlock>,
    separator: String = "\n\n",
    limit: Int = PAGE_LIMIT,
): List<ExpenseBlock> =
    buildList {
        var current = ExpenseBlock("")
        for (block in blocks.filter { it.html.isNotBlank() }) {
            val combined = if (current.html.isEmpty()) block.html else current.html + separator + block.html
            if (fitsExpensePage(combined, limit)) {
                current = ExpenseBlock(combined, current.numbers + block.numbers)
            } else {
                if (current.html.isNotEmpty()) add(current)
                val pages = if (fitsExpensePage(block.html, limit)) listOf(block.html) else splitExpenseBlock(block.html, limit)
                addAll(pages.dropLast(1).map { block.copy(html = it) })
                current = block.copy(html = pages.last())
            }
        }
        if (current.html.isNotEmpty()) add(current)
    }

private fun fitsExpensePage(
    html: String,
    limit: Int,
): Boolean = plainExpenseHtml(html).length <= limit && html.toByteArray().size <= HTML_BYTES

private fun splitExpenseBlock(
    html: String,
    limit: Int,
): List<String> =
    buildList {
        val tags = mutableListOf<String>()
        val page = StringBuilder()
        var length = 0

        fun closingTags() =
            tags.asReversed().joinToString("") { tag ->
                val name = tag.substring(1).substringBefore('>').substringBefore(' ')
                "</$name>"
            }

        for (match in tokens.findAll(html)) {
            val token = match.value
            when {
                token.startsWith("</") -> {
                    tags.removeLast()
                    page.append(token)
                }
                token.startsWith("<") -> {
                    tags.add(token)
                    page.append(token)
                }
                else -> {
                    val entity = token.startsWith("&")
                    val pieces = if (entity) listOf(token) else telegramChunks(token, limit / 2)
                    for (piece in pieces) {
                        val size = if (entity) 1 else piece.length
                        if (length + size > limit || page.length + piece.length > PAGE_LIMIT + PAGE_LIMIT / 2) {
                            add(page.toString() + closingTags())
                            page.clear()
                            tags.forEach { page.append(it) }
                            length = 0
                        }
                        page.append(piece)
                        length += size
                    }
                }
            }
        }
        if (length > 0) add(page.toString())
    }
