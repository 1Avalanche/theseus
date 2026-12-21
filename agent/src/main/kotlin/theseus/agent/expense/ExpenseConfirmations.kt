package theseus.agent.expense

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import theseus.agent.core.CoreUser
import theseus.agent.system.BotReply
import java.time.Clock
import java.time.Instant

/** Формирует карточку на основе предпросмотра core и сохраняет параметры подтверждения. */
internal class ExpenseConfirmations(
    private val cards: ExpenseCards,
    private val render: ExpenseRender,
    private val clock: Clock,
    private val read: suspend (CoreUser, JsonObject) -> JsonObject,
) {
    suspend fun choose(
        user: CoreUser,
        key: String,
        intent: ExpenseIntent,
        link: ExpenseLink?,
        source: Instant,
        candidates: List<JsonObject>,
    ): BotReply {
        fun label(account: JsonObject): String {
            val base = render.accountLabel(account)
            return if (intent.action == "delete_account") {
                render.text("delete_choice", "account" to base, "id" to account.requiredNumber("id").toString())
            } else {
                base
            }
        }
        val buttons =
            candidates.mapIndexed { index, account ->
                val body =
                    buildJsonObject {
                        put("intent", Json.encodeToJsonElement(ExpenseIntent.serializer(), intent.forChoice(account.accountChoice())))
                        put("account", account.requiredNumber("id"))
                    }
                val mode = if (intent.action == "delete_account") "delete_intent" else "intent"
                listOf(cards.button(user, "$key:choose:$index", label(account), mode, body, source))
            }
        val descriptions =
            candidates.map {
                val state = read(user, request("snapshot", it.requiredNumber("id")))
                render.text(
                    "choice_line",
                    "account" to label(it),
                    "people" to
                        state.rows("people").joinToString(", ") { person ->
                            person.string("name").orEmpty()
                        },
                )
            }
        val reply = BotReply((listOf(render.text("choose")) + descriptions).joinToString("\n"), buttons)
        val choices =
            candidates.map {
                AccountChoice(it.requiredNumber("id"), it.string("name").orEmpty(), it.string("archived_at") == null)
            }
        return cards.linked(
            reply,
            ExpenseLink(entries = link?.entries.orEmpty(), draft = intent, source = source.toString(), choices = choices, view = "choice"),
        )
    }

    @Suppress("CyclomaticComplexMethod") // Карточки строятся из разных вариантов предпросмотра.
    suspend fun preview(
        user: CoreUser,
        key: String,
        body: JsonObject,
    ): BotReply {
        val beforeWrite = read(user, JsonObject(body + ("preview" to JsonPrimitive(true))))
        val action = body.string("action")
        if (action == "delete_accounts") return group(user, key, body, beforeWrite)
        val snapshot = beforeWrite.obj("snapshot")
        if (action == "delete_account") {
            return confirm(user, key, body, render.deletePreview(snapshot, beforeWrite.requiredNumber("entry_count")))
        }
        val duplicate = beforeWrite.boolean("duplicate")
        val former = beforeWrite["before"] as? JsonObject
        val after = beforeWrite.rows("after")
        val bullet = render.confirmationPrompt(action, duplicate, body.string("name").orEmpty())
        val name = snapshot.obj("account").string("name").orEmpty()
        val lines = mutableListOf(if (action == "purchase") render.text("account_heading", "name" to name) else name)
        if (former != null) lines += render.text("before", "entry" to render.entry(snapshot, former))
        lines +=
            after.map {
                val compact =
                    action == "purchase" &&
                        it.rows("shares").mapNotNull { share -> share.number("person") }.toSet() ==
                        ExpensePeople(snapshot).active().toSet()
                val text = render.entry(snapshot, it, compact)
                if (former == null) text else render.text("after", "entry" to text)
            }
        val total = beforeWrite.number("batch_total")
        if (after.size > 1 && total != null) lines += render.text("batch_total", "amount" to money(total))
        if (action == "archive") lines += render.summary(snapshot, "brief")
        if (action != "purchase" || duplicate) lines += bullet
        val confirmed =
            when {
                duplicate -> JsonObject(body + ("force" to JsonPrimitive(true)))
                action == "categorize" -> JsonObject(body + ("entries" to JsonArray(after.map { JsonPrimitive(it.requiredNumber("id")) })))
                else -> body
            }
        return confirm(user, key, confirmed, lines.joinToString("\n"), duplicate)
    }

    private suspend fun group(
        user: CoreUser,
        key: String,
        body: JsonObject,
        preview: JsonObject,
    ): BotReply {
        val scope = requireNotNull(body.string("scope"))
        require(scope in setOf("all", "archive") && preview.string("scope") == scope)
        val accounts = preview.rows("accounts")
        if (accounts.isEmpty()) return cards.linked(BotReply(render.text("group_empty.$scope")), ExpenseLink(view = "result"))
        val wire = body.with("fingerprint", requireNotNull(preview.string("fingerprint")))
        val label = if (scope == "archive") "archive_clear_confirm" else "delete_confirm"
        val issued = clock.instant()
        val yes = cards.button(user, "$key:confirm", render.text("button.$label"), "confirm", wire, issued)
        return cards.linkedJournal(
            render.groupDeletion(scope, accounts),
            listOf(listOf(yes, cards.cancel(yes))),
            ExpenseLink(source = issued.toString(), view = "confirmation", expected = "button"),
        )
    }

    suspend fun confirm(
        user: CoreUser,
        key: String,
        body: JsonObject,
        text: String,
        duplicate: Boolean = false,
    ): BotReply {
        val action = body.string("action")
        val label =
            when {
                duplicate -> "force"
                action == "archive" -> "archive"
                action == "reopen" -> "reopen"
                action == "delete_account" -> "delete_confirm"
                else -> "confirm"
            }
        val issued = clock.instant()
        val yes = cards.button(user, "$key:confirm", render.text("button.$label"), "confirm", body, issued)
        return cards.linked(
            BotReply(text, listOf(listOf(yes, cards.cancel(yes)))),
            ExpenseLink(
                body.number("account"),
                source = issued.toString(),
                view = "confirmation",
                expected = "button",
                confirmation = yes.data.substringAfterLast(':'),
            ),
        )
    }
}
