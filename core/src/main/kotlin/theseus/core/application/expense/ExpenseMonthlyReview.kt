package theseus.core.application.expense

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import theseus.core.application.NotificationButton
import theseus.core.application.Notifier
import theseus.core.application.NotifyResult
import theseus.core.domain.expense.ExpenseAccount
import theseus.core.texts.Texts
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZonedDateTime

data class ExpenseReviewRef(
    val owner: Long,
    val account: Long,
)

/** В PostgreSQL хранятся срок и исход доставки одного вопроса за жизнь счёта. */
interface ExpenseReviewRepository {
    suspend fun due(at: Instant): List<ExpenseReviewRef>

    suspend fun deliver(
        ref: ExpenseReviewRef,
        at: Instant,
        send: suspend (Long, ExpenseAccount) -> NotifyResult,
    )

    suspend fun pending(ref: ExpenseReviewRef): Boolean

    suspend fun keep(
        ref: ExpenseReviewRef,
        at: Instant,
    ): Boolean
}

/** Через календарный месяц в исходной зоне, с обычными правилами разрешения разрывов и повторов Java Time. */
fun expenseReviewDue(account: ExpenseAccount): Instant {
    val local = LocalDateTime.ofInstant(account.createdAt, account.zone).plusMonths(1)
    return ZonedDateTime.of(local, account.zone).toInstant()
}

class ExpenseMonthlyReview(
    private val repository: ExpenseReviewRepository,
    private val notifier: Notifier,
    private val texts: Texts,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(ExpenseMonthlyReview::class.java)

    fun start(
        scope: CoroutineScope,
        interval: Duration,
    ) = scope.launch {
        while (isActive) {
            try {
                tick()
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                log.warn("Вопрос об общих расходах отложен: {}", e.javaClass.simpleName)
            }
            delay(interval.toMillis())
        }
    }

    suspend fun tick() {
        val now = clock.instant()
        for (review in repository.due(now)) {
            repository.deliver(review, now) { chat, account ->
                notifier.sendWithButtons(
                    chat,
                    texts.get("expense.monthly", mapOf("name" to account.name)),
                    listOf(
                        NotificationButton(texts.get("expense.keep"), "xm:k:${account.id}"),
                        NotificationButton(texts.get("expense.archive"), "xm:a:${account.id}"),
                    ),
                )
            }
        }
    }
}
