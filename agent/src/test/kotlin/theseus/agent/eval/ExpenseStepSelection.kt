package theseus.agent.eval

import java.security.MessageDigest

internal class ExpenseStepSelection(
    arguments: List<String>,
    knownCases: Set<String>,
    knownModels: List<String>,
) {
    private val pairs =
        arguments
            .map { argument ->
                val case = argument.substringBefore('=')
                val model = argument.substringAfter('=', "")
                require(case in knownCases && model in knownModels) { "Ожидается известная пара шаг=модель" }
                case to model
            }.toSet()

    init {
        require(pairs.size == arguments.size) { "Шаг и модель указаны повторно" }
    }

    val keys = pairs.map { (case, model) -> "$case=$model" }.sorted()
    val suffix =
        if (keys.isEmpty()) {
            ""
        } else {
            val digest = MessageDigest.getInstance("SHA-256").digest(keys.joinToString("\n").toByteArray())
            "-selection-" + digest.joinToString("") { "%02x".format(it) }
        }

    fun includesCase(id: String): Boolean = pairs.isEmpty() || pairs.any { it.first == id }

    fun includesModel(model: String): Boolean = pairs.isEmpty() || pairs.any { it.second == model }

    fun includes(
        id: String,
        model: String,
    ): Boolean = pairs.isEmpty() || (id to model) in pairs
}
