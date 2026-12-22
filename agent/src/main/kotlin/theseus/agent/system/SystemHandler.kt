package theseus.agent.system

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import theseus.agent.core.CoreClient
import theseus.agent.core.CoreUser
import theseus.agent.expense.completedExpense
import theseus.agent.pipeline.DialogReplies
import theseus.agent.texts.Texts

/** Системные события сохраняются до исполнения. Повтор использует исходный снимок и ключи операций. */
@Suppress("TooManyFunctions") // Общий жизненный цикл системных команд и кнопок.
class SystemHandler(
    private val core: CoreClient,
    private val store: AgentStore,
    private val operations: OutgoingOperations,
    private val onboarding: Onboarding,
    private val admin: AdminCommands,
    private val adminChatId: Long,
    private val botUsername: String,
    private val texts: Texts,
    private val hardDelete: HardDelete? = null,
    private val reminderActions: theseus.agent.pipeline.ReminderActions? = null,
    private val deliveryActions: DeliveryActions = DeliveryActions(operations, texts),
    private val dialogs: theseus.agent.dialog.DialogStore? = null,
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
    private val expenses: theseus.agent.expense.ExpenseFlow? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val dialogue = DialogReplies(texts)

    /** null означает обычный текст для LLM; системное событие всегда даёт ресурсный ответ. */
    suspend fun handle(input: Incoming): BotReply? {
        val user = core.findUserByChat(input.chatId)
        val previous = store.findEvent(input.id)
        if (previous != null) return resume(previous)
        val command =
            input.text
                .orEmpty()
                .trim()
                .takeWhile { !it.isWhitespace() }
                .substringBefore('@')
        val proposal = user?.let { store.proposal(it.id) }
        val system =
            user?.isActive != true ||
                input.text == null ||
                input.callback != null ||
                command in AdminCommands.commands ||
                command in setOf("/start", "/help", "/version", "/timezone") ||
                (expenses != null && command == "/expenses") ||
                proposal != null
        if (!system) return null
        val event = store.beginEvent(EventSnapshot(input, user, proposal))
        return resume(event)
    }

    suspend fun resume(event: StoredEvent): BotReply {
        val persisted = store.findEvent(event.snapshot.input.id) ?: return BotReply("")
        if (persisted.snapshot.input.chatId == 0L && persisted.delivered) return BotReply("")
        val snapshot = persisted.snapshot
        val input = snapshot.input
        val current = core.findUserByChat(input.chatId)
        val denied = accessDenied(snapshot, current, texts)
        return when {
            denied != null -> denied
            persisted.delivered -> BotReply("")
            persisted.reply != null -> requireNotNull(persisted.reply)
            else -> {
                val reply =
                    if (snapshot.dialogue && current?.isActive == true) {
                        reminderActions?.recoverDialogue(input.id, current) ?: process(snapshot)
                    } else {
                        process(snapshot)
                    }
                rememberRecovered(snapshot.dialogue, current, input.id, reply)
                store.finishWithParts(input.id, reply)
                reply
            }
        }
    }

    private suspend fun rememberRecovered(
        dialogue: Boolean,
        user: CoreUser?,
        eventId: String,
        reply: BotReply,
    ) {
        if (dialogue && user != null) dialogs?.completeEvent(user.id, eventId, reply.text, clock.instant())
    }

    /** До LLM сохраняется маркер начала, без самого текста: незавершённое изменение не исполняется заново. */
    suspend fun beginDialogue(input: Incoming): StoredEvent =
        store.beginEvent(
            EventSnapshot(input.copy(text = null), core.findUserByChat(input.chatId), null, dialogue = true),
        )

    private suspend fun process(snapshot: EventSnapshot): BotReply {
        val input = snapshot.input
        val user = snapshot.user
        val command =
            input.text
                .orEmpty()
                .trim()
                .takeWhile { !it.isWhitespace() }
                .substringBefore('@')
        return when {
            snapshot.dialogue -> BotReply(texts.get("reply.unconfirmed"))
            user == null -> activate(input, command)
            !user.isSupported -> BotReply(texts.get("system.unsupported_state"))
            input.text == null && input.callback == null -> BotReply(texts.get("reply.text_only"))
            command == "/hard_delete" -> deleteUser(input, user.id)
            user.status == "onboarding" ->
                if (command == "/version") {
                    BotReply(requireNotNull(dialogue.commandReply("/version")))
                } else {
                    onboarding.handle(snapshot)
                }
            !user.isActive -> BotReply(texts.get("access.revoked"))
            else -> processActive(snapshot, command)
        }
    }

    private suspend fun processActive(
        snapshot: EventSnapshot,
        command: String,
    ): BotReply {
        val input = snapshot.input
        val user = requireNotNull(snapshot.user)
        return when {
            command in AdminCommands.commands ->
                if (input.chatId == adminChatId) {
                    admin.handle(input, botUsername)
                } else {
                    BotReply(texts.get("admin.forbidden"))
                }
            command == "/timezone" -> rememberAction(input, user, command, onboarding.startChange(user))
            command == "/expenses" && expenses != null ->
                rememberAction(input, user, texts.get("context.expense_menu"), expenses.menu(user, input.id))
            isZoneSelection(snapshot, command) -> onboarding.handle(snapshot)
            input.callback != null -> callback(input, user)
            else -> rememberAction(input, user, command, commandReply(input, command))
        }
    }

    private fun isZoneSelection(
        snapshot: EventSnapshot,
        command: String,
    ): Boolean =
        snapshot.proposal != null &&
            command !in setOf("/start", "/help", "/version") &&
            (snapshot.input.callback == null || snapshot.input.callback.startsWith("ob:"))

    private suspend fun callback(
        input: Incoming,
        user: CoreUser,
    ): BotReply {
        val reply =
            when {
                input.callback?.let { it.startsWith("ex:") || it.startsWith("xm:") } == true && expenses != null ->
                    expenses.callback(input, user)
                input.callback?.startsWith("snz:") == true -> deliveryActions.callback(input, user)
                else -> reminderActions?.callback(input, user) ?: BotReply(texts.get("onboarding.stale"))
            }
        val action =
            when {
                input.callback?.startsWith("ex:n:") == true -> "context.expense_cancel"
                input.callback?.startsWith("ex:") == true || input.callback?.startsWith("xm:") == true -> "context.expense_button"
                else -> "context.button"
            }
        return rememberAction(input, user, texts.get(action), reply)
    }

    private suspend fun rememberAction(
        input: Incoming,
        user: CoreUser,
        action: String,
        reply: BotReply,
    ): BotReply {
        dialogs?.let { memory ->
            val now = clock.instant()
            val session = memory.open(user.id, user.chatId, now)
            memory.append(session.id, user.id, input.id, theseus.agent.llm.Role.USER, action, now)
            val saved = input.callback?.takeIf { it.startsWith("ex:y:") }?.let { store.completedExpense(user, it) }
            val history = if (saved == null) reply.text else texts.get("context.completed", mapOf("data" to saved.toString()))
            memory.append(session.id, user.id, input.id, theseus.agent.llm.Role.ASSISTANT, history, now)
        }
        return reply
    }

    private suspend fun deleteUser(
        input: Incoming,
        userId: Long,
    ): BotReply {
        if (input.chatId != adminChatId) return BotReply(texts.get("admin.forbidden"))
        return hardDelete?.handle(input, userId) ?: BotReply(texts.get("hard_delete.disabled"))
    }

    private fun commandReply(
        input: Incoming,
        command: String,
    ): BotReply {
        val reply = requireNotNull(dialogue.commandReply(input.text.orEmpty()))
        if (command != "/help" || input.chatId != adminChatId) return BotReply(reply)
        val deleteHelp = if (hardDelete != null) "\n" + texts.get("hard_delete.help") else ""
        return BotReply(reply + "\n" + texts.get("admin.help") + deleteHelp)
    }

    private suspend fun activate(
        input: Incoming,
        command: String,
    ): BotReply {
        val code =
            input.text
                ?.trim()
                ?.split(Regex("\\s+"))
                ?.takeIf { command == "/start" && it.size == 2 }
                ?.get(1)
                ?: return BotReply(texts.get("access.invite"))
        val result =
            operations.perform(
                "${input.id}:activate",
                "POST",
                "/users/activate",
                buildJsonObject {
                    put("chat_id", input.chatId)
                    put("invite_code", code)
                },
            )
        if (!result.successful) return errorReply(result, texts)
        val activated = json.decodeFromJsonElement(CoreUser.serializer(), result.body.getValue("user"))
        val invite = result.body.getValue("invite").jsonObject
        return onboarding.prompt(activated, input.firstName).copy(
            adminNotice =
                texts.get(
                    "onboarding.activated",
                    mapOf("id" to invite.value("id"), "user_id" to activated.id.toString(), "label" to invite.value("label")),
                ),
        )
    }
}

private fun accessDenied(
    snapshot: EventSnapshot,
    current: CoreUser?,
    texts: Texts,
): BotReply? =
    when {
        current != null && !current.isSupported -> BotReply(texts.get("system.unsupported_state"))
        current?.status == "revoked" -> BotReply(texts.get("access.revoked"))
        snapshot.user != null && current?.id != snapshot.user.id -> BotReply(texts.get("access.revoked"))
        else -> null
    }
