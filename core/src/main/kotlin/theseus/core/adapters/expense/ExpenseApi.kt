package theseus.core.adapters.expense

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import theseus.core.adapters.canonical
import theseus.core.application.AccountsService
import theseus.core.application.ExpenseArchivePosition
import theseus.core.application.ExpenseDeletionScope
import theseus.core.application.ExpenseRevision
import theseus.core.application.NewExpenseAccount
import theseus.core.application.OperationReply
import theseus.core.application.OperationRequest
import theseus.core.application.Operations
import theseus.core.application.expense.ExpenseService
import theseus.core.application.expense.JournalPosition
import theseus.core.domain.DomainException
import theseus.core.domain.ErrorCode
import theseus.core.domain.expense.ExpenseLedger
import theseus.core.domain.expense.ExpenseParticipant
import theseus.core.domain.user.AccountException
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.util.Base64
import java.util.UUID

/** Общий адаптер чтения MCP и REST, подтверждённая запись через журнал операций REST. */
@Suppress("TooManyFunctions")
class ExpenseApi(
    private val service: ExpenseService,
    private val operations: Operations,
    private val clock: Clock,
    private val reviews: theseus.core.application.expense.ExpenseReviewRepository? = null,
) {
    private val repository = service.repository

    fun install(route: Route) {
        route.post("/internal/v1/expenses/{owner}") {
            val reply =
                safe {
                    val owner = requireNotNull(call.parameters["owner"]?.toLongOrNull())
                    val raw = Json.parseToJsonElement(call.receiveText()).jsonObject
                    val request = Json.decodeFromJsonElement(ExpenseRequest.serializer(), raw)
                    if ("include_previous_expenses" in raw) {
                        require(request.action == "add_person" && request.includePreviousExpenses != null)
                    }
                    if (request.initialPurchases.isNotEmpty()) {
                        require(request.action in setOf("create", "add_person") && request.purchases.isEmpty())
                    }
                    if (request.action == "delete_accounts") {
                        request.deletionScope()
                        val fields = if (request.preview) groupPreviewFields else groupChangeFields
                        require(raw.keys == fields)
                        if (request.preview) require(call.request.headers["Idempotency-Key"] == null)
                    }
                    if (request.action in reads || request.preview) {
                        OperationReply(HttpStatusCode.OK.value, read(owner, request).toString())
                    } else {
                        val id = UUID.fromString(requireNotNull(call.request.headers["Idempotency-Key"]))
                        execute(owner, id, request, raw)
                    }
                }
            call.respondText(reply.body, ContentType.Application.Json, HttpStatusCode.fromValue(reply.status))
        }
    }

    suspend fun mcp(
        owner: Long?,
        account: Long?,
    ): OperationReply =
        safe {
            if (owner == null) throw DomainException(ErrorCode.USER_INACTIVE)
            OperationReply(
                HttpStatusCode.OK.value,
                read(
                    owner,
                    ExpenseRequest(
                        if (account ==
                            null
                        ) {
                            "accounts"
                        } else {
                            "snapshot"
                        },
                        account,
                    ),
                ).toString(),
            )
        }

    private suspend fun execute(
        owner: Long,
        id: UUID,
        request: ExpenseRequest,
        raw: JsonObject,
    ): OperationReply {
        val operation =
            OperationRequest(
                id,
                "agent",
                "POST /expenses/${request.action}",
                AccountsService.hashCode("$owner\n${canonical(raw)}"),
                owner,
            )
        return operations.execute(operation, clock.instant(), authorize = {
            if (request.action in setOf("create", "delete_account", "delete_accounts")) {
                repository.listActive(owner)
            } else {
                service.find(owner, requireNotNull(request.account))
            }
        }) {
            if (request.action != "monthly_keep") service.requireConfirmation(Instant.parse(requireNotNull(request.confirmedAt)))
            OperationReply(HttpStatusCode.OK.value, change(owner, request).toString())
        }
    }

    private suspend fun read(
        owner: Long,
        request: ExpenseRequest,
    ): JsonObject =
        when (request.action) {
            "accounts" -> buildJsonObject { put("accounts", repository.listActive(owner).array { it.json() }) }
            "archive_list" -> archivePage(owner, request)
            "dialog_context" ->
                buildJsonObject {
                    put(
                        "accounts",
                        repository.dialogContext(owner).array {
                            buildJsonObject {
                                put("name", it.name)
                                put("categories", it.categories.array(::JsonPrimitive))
                                put("people", it.people.array(::JsonPrimitive))
                                put("owner", it.owner)
                            }
                        },
                    )
                }
            "delete_accounts" -> {
                val selection = repository.deletionSelection(owner, request.deletionScope())
                buildJsonObject {
                    put("scope", request.scope)
                    put(
                        "accounts",
                        selection.accounts.array { account ->
                            buildJsonObject {
                                put("id", account.id)
                                put("name", account.name)
                                put("version", account.version)
                                put("archived_at", account.archivedAt?.toString())
                            }
                        },
                    )
                    put("fingerprint", selection.fingerprint)
                }
            }
            "create" -> previewCreate(owner, request)
            else -> {
                val ledger = service.find(owner, requireNotNull(request.account))
                when (request.action) {
                    "snapshot" -> ledger.json()
                    "report" -> JsonObject(ledger.json() + ("purchases" to ledger.purchases.filterNot { it.voided }.array { it.json() }))
                    "journal" -> journalPage(ledger, request)
                    "monthly_status" ->
                        buildJsonObject {
                            put("pending", reviews?.pending(ledger.reviewRef()) == true)
                        }
                    "purchase_entry", "repayment_entry" -> existingEntry(ledger, request)
                    "add_person" -> previewAddition(ledger, request)
                    else -> preview(ledger, request)
                }
            }
        }

    private suspend fun archivePage(
        owner: Long,
        request: ExpenseRequest,
    ): JsonObject {
        require(request.limit in 1..ExpenseService.MAX_PAGE)
        val position = request.cursor?.let(::decode)
        require(position == null || (position.owner == owner && position.account == null && position.kind == "archive"))
        val accounts =
            repository.listArchive(
                owner,
                position?.let { ExpenseArchivePosition(Instant.parse(it.date), it.id) },
                request.limit + 1,
            )
        return buildJsonObject {
            val shown = accounts.take(request.limit)
            put("accounts", shown.array { it.json() })
            put(
                "cursor",
                accounts.getOrNull(request.limit)?.let {
                    val tail = shown.last()
                    encode(ExpenseCursor(owner, date = requireNotNull(tail.archivedAt).toString(), id = tail.id, kind = "archive"))
                },
            )
        }
    }

    private fun journalPage(
        ledger: ExpenseLedger,
        request: ExpenseRequest,
    ): JsonObject {
        val account = ledger.account
        val cursor = request.cursor?.let(::decode)
        require(cursor == null || (cursor.owner == account.ownerId && cursor.account == account.id && cursor.filter == request.filter))
        if (cursor != null && (cursor.version != account.version || !cursor.ascending)) {
            throw DomainException(ErrorCode.CONFIRMATION_STALE)
        }
        val position = cursor?.let { JournalPosition(LocalDate.parse(it.date), it.id, it.kind) }
        val page = service.journal(ledger, request.filter.domain(), position, request.limit)
        return buildJsonObject {
            put("account", account.json())
            put("people", ledger.participants.array { it.json() })
            put("categories", ledger.categories.array { it.json() })
            put("entries", page.entries.array { it.purchase?.json() ?: requireNotNull(it.repayment).json() })
            put("total", page.totalKopecks)
            put(
                "cursor",
                page.next?.let {
                    encode(
                        ExpenseCursor(
                            account.ownerId,
                            account.id,
                            account.version,
                            request.filter,
                            it.date.toString(),
                            it.id,
                            it.kind,
                            ascending = true,
                        ),
                    )
                },
            )
        }
    }

    private fun existingEntry(
        ledger: ExpenseLedger,
        request: ExpenseRequest,
    ): JsonObject {
        val id = requireNotNull(request.entry)
        return if (request.action.contains("purchase")) {
            ledger.purchases.firstOrNull { it.id == id }?.json()
        } else {
            ledger.repayments.firstOrNull { it.id == id }?.json()
        } ?: throw DomainException(ErrorCode.NOT_FOUND)
    }

    private suspend fun previewCreate(
        owner: Long,
        request: ExpenseRequest,
    ): JsonObject {
        repository.listActive(owner)
        if (request.initialPurchases.isNotEmpty()) return previewInitial(request.newLedger(owner, clock.instant()), request)
        return buildJsonObject {
            put("name", requireNotNull(request.name))
            put("names", request.names.array(::JsonPrimitive))
        }
    }

    private fun previewInitial(
        ledger: ExpenseLedger,
        request: ExpenseRequest,
    ): JsonObject {
        val version = if (request.action == "create") ledger.account.version else request.version
        val purchase = request.copy(action = "purchase", version = version, purchases = request.initialPurchases)
        return preview(ledger.withProposedParticipants(request), purchase)
    }

    private fun previewAddition(
        ledger: ExpenseLedger,
        request: ExpenseRequest,
    ): JsonObject {
        if (request.version != ledger.account.version) throw DomainException(ErrorCode.CONFIRMATION_STALE)
        if (!ledger.account.isActive) throw DomainException(ErrorCode.INVALID_STATE)
        if (request.initialPurchases.isNotEmpty()) return previewInitial(ledger, request)
        return preview(ledger.withProposedParticipants(request), request)
    }

    private fun preview(
        ledger: ExpenseLedger,
        request: ExpenseRequest,
    ): JsonObject =
        buildJsonObject {
            val account = ledger.account
            if (request.version != account.version) throw DomainException(ErrorCode.CONFIRMATION_STALE)
            if (!account.isActive && request.action !in setOf("reopen", "delete_account")) throw DomainException(ErrorCode.INVALID_STATE)
            put("snapshot", ledger.json())
            when (request.action) {
                "purchase", "edit_purchase" -> previewPurchases(ledger, request)
                "repayment", "edit_repayment" -> {
                    val draft = service.previewRepayment(ledger, requireNotNull(request.repayment).draft())
                    if (request.action == "edit_repayment") put("before", existingEntry(ledger, request))
                    put("after", listOf(draft).array { it.json() })
                    put("duplicate", request.action == "repayment" && service.duplicateRepayment(ledger, draft))
                }
                "void_purchase", "void_repayment" -> put("before", existingEntry(ledger, request))
                "categorize" -> put("after", service.categoryPurchases(ledger, request.entries, request.names).array { it.json() })
                "delete_account" -> put("entry_count", ledger.purchases.size.toLong() + ledger.repayments.size)
                "archive", "reopen", "category", "add_person", "rename_person", "leave_person", "return_person", "owner_person" -> Unit
                else -> invalid()
            }
        }

    private fun kotlinx.serialization.json.JsonObjectBuilder.previewPurchases(
        ledger: ExpenseLedger,
        request: ExpenseRequest,
    ) {
        val drafts = request.purchases.map { service.previewPurchase(ledger, it.draft()) }
        require(drafts.isNotEmpty())
        if (request.action == "edit_purchase") {
            require(drafts.size == 1)
            put("before", existingEntry(ledger, request))
        }
        put("after", drafts.array { it.json() })
        put("batch_total", drafts.fold(0L) { total, purchase -> Math.addExact(total, purchase.totalKopecks) })
        put("duplicate", request.action == "purchase" && service.duplicatePurchases(ledger, drafts).isNotEmpty())
    }

    @Suppress("CyclomaticComplexMethod") // Диспетчер команд с явным соответствием методам репозитория.
    private suspend fun change(
        owner: Long,
        request: ExpenseRequest,
    ): JsonObject {
        if (request.action == "monthly_keep") {
            val ref =
                theseus.core.application.expense
                    .ExpenseReviewRef(owner, requireNotNull(request.account))
            val kept = reviews?.keep(ref, clock.instant()) == true
            return buildJsonObject { put("kept", kept) }
        }
        if (request.action == "create") {
            val created =
                repository
                    .create(
                        owner,
                        NewExpenseAccount(requireNotNull(request.name), request.names, request.ownerPosition),
                        clock.instant(),
                    )
            return withInitialPurchases(owner, created, created.participants, request)
        }
        if (request.action == "delete_accounts") {
            val count = repository.deleteSelection(owner, request.deletionScope(), requireNotNull(request.fingerprint))
            return buildJsonObject {
                put("deleted_count", count)
                put("scope", request.scope)
            }
        }
        val revision = ExpenseRevision(requireNotNull(request.account), requireNotNull(request.version))
        if (request.action == "delete_account") {
            repository.delete(owner, revision)
            return buildJsonObject { put("deleted", true) }
        }
        val entry = { requireNotNull(request.entry) }
        if (request.action in setOf("purchase", "repayment")) return addTransactions(owner, revision, request)
        when (request.action) {
            "edit_purchase" -> repository.editPurchase(owner, revision, entry(), requireNotNull(request.purchases.singleOrNull()).draft())
            "edit_repayment" -> repository.editRepayment(owner, revision, entry(), requireNotNull(request.repayment).draft())
            "void_purchase" -> repository.editPurchase(owner, revision, entry(), null)
            "void_repayment" -> repository.editRepayment(owner, revision, entry(), null)
            "add_person" -> {
                val added =
                    repository.addParticipants(
                        owner,
                        revision,
                        request.names.ifEmpty { listOf(requireNotNull(request.name)) },
                        request.ownerPosition,
                        request.includePreviousExpenses,
                    )
                return withInitialPurchases(owner, service.find(owner, revision.accountId), added, request)
            }
            "rename_person" -> repository.nameParticipant(owner, revision, entry(), requireNotNull(request.name))
            "leave_person", "return_person" -> repository.setParticipantActive(owner, revision, entry(), request.action == "return_person")
            "category" -> repository.addCategory(owner, revision, requireNotNull(request.name))
            "categorize" -> repository.categorize(owner, revision, request.entries, requireNotNull(request.name))
            "owner_person" -> repository.identifyOwner(owner, revision, entry())
            "archive" -> repository.archive(owner, revision, clock.instant())
            "reopen" -> repository.reopen(owner, revision)
            else -> invalid()
        }
        return service.find(owner, revision.accountId).json()
    }

    private suspend fun withInitialPurchases(
        owner: Long,
        ledger: ExpenseLedger,
        added: List<ExpenseParticipant>,
        request: ExpenseRequest,
    ): JsonObject {
        if (request.initialPurchases.isEmpty()) return ledger.json()
        val revision = ExpenseRevision(ledger.account.id, ledger.account.version)
        val purchases = request.initialPurchases.map { it.resolveParticipants(added) }
        return addTransactions(owner, revision, request.copy(action = "purchase", purchases = purchases))
    }

    private suspend fun addTransactions(
        owner: Long,
        revision: ExpenseRevision,
        request: ExpenseRequest,
    ): JsonObject {
        val applied =
            if (request.action == "purchase") {
                service.applyPurchases(owner, revision, request.purchases.map(PurchaseInput::draft), request.force).map { it.id }
            } else {
                listOf(service.applyRepayment(owner, revision, requireNotNull(request.repayment).draft(), request.force).id)
            }
        val snapshot = service.find(owner, revision.accountId).json()
        return JsonObject(snapshot + ("applied" to applied.array(::JsonPrimitive)))
    }

    private suspend fun safe(action: suspend () -> OperationReply): OperationReply =
        try {
            action()
        } catch (error: DomainException) {
            val status =
                when (error.error) {
                    ErrorCode.NOT_FOUND -> HttpStatusCode.NotFound.value
                    ErrorCode.USER_INACTIVE -> HttpStatusCode.Forbidden.value
                    ErrorCode.INVALID_ARGUMENTS -> HttpStatusCode.BadRequest.value
                    else -> HttpStatusCode.Conflict.value
                }
            error(status, error.error.code, error.details)
        } catch (e: AccountException) {
            error(HttpStatusCode.Conflict.value, e.code)
        } catch (_: IllegalArgumentException) {
            error(HttpStatusCode.BadRequest.value, "invalid_arguments")
        } catch (_: DateTimeException) {
            error(HttpStatusCode.BadRequest.value, "invalid_arguments")
        } catch (_: ArithmeticException) {
            error(HttpStatusCode.BadRequest.value, "invalid_arguments")
        }

    private fun error(
        status: Int,
        code: String,
        details: Map<String, String> = emptyMap(),
    ) = OperationReply(
        status,
        buildJsonObject {
            put(
                "error",
                buildJsonObject {
                    put("code", code)
                    put("details", JsonObject(details.mapValues { JsonPrimitive(it.value) }))
                },
            )
        }.toString(),
    )

    private companion object {
        val reads =
            setOf(
                "accounts",
                "archive_list",
                "snapshot",
                "report",
                "journal",
                "purchase_entry",
                "repayment_entry",
                "monthly_status",
                "dialog_context",
            )
        val groupPreviewFields = setOf("action", "scope", "preview")
        val groupChangeFields = setOf("action", "scope", "fingerprint", "confirmed_at")
    }
}

@Serializable
private data class ExpenseCursor(
    val owner: Long,
    val account: Long? = null,
    val version: Long? = null,
    val filter: FilterInput? = null,
    val date: String,
    val id: Long,
    val kind: String,
    val ascending: Boolean = false,
)

private fun encode(cursor: ExpenseCursor): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(Json.encodeToString(cursor).encodeToByteArray())

private fun decode(cursor: String): ExpenseCursor {
    require(cursor.length <= MAX_CURSOR_LENGTH)
    return Json.decodeFromString(Base64.getUrlDecoder().decode(cursor).decodeToString())
}

private fun invalid(): Nothing = throw DomainException(ErrorCode.INVALID_ARGUMENTS)

private fun ExpenseRequest.deletionScope(): ExpenseDeletionScope =
    when (scope) {
        "all" -> ExpenseDeletionScope.ALL
        "archive" -> ExpenseDeletionScope.ARCHIVE
        else -> invalid()
    }

private const val MAX_CURSOR_LENGTH = 2048

private fun ExpenseLedger.reviewRef() =
    theseus.core.application.expense
        .ExpenseReviewRef(account.ownerId, account.id)
