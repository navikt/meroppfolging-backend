package no.nav.syfo.outbox

import net.logstash.logback.marker.Markers.appendEntries
import no.nav.syfo.documentFailureFields
import no.nav.syfo.logger
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import kotlin.random.Random

data class OutboxWorkerConfig(val batchSize: Int = 250, val retryJitterRatio: Double = 0.2,) {
    init {
        require(batchSize > 0) { "batchSize must be greater than zero" }
        require(retryJitterRatio >= 0.0 && retryJitterRatio < 1.0) { "retryJitterRatio must be in [0.0, 1.0)" }
    }
}

data class OutboxBatchResult(
    val sent: Int = 0,
    val cancelled: Int = 0,
    val retryScheduled: Int = 0,
    val claimLost: Int = 0,
    val processingFailed: Int = 0,
) {
    val processed: Int
        get() = sent + cancelled + retryScheduled + claimLost + processingFailed
}

/**
 * Runs on every replica without leader election. Claims are short statements, handlers run without
 * an open transaction, and leases recover rows after crashes and timeouts. Delivery is at least once.
 * An interrupted thread, normally at shutdown, stops at once and leaves unfinished claims to their lease.
 */
@Component
class OutboxWorker(
    private val outboxDAO: OutboxDAO,
    handlers: List<OutboxMessageHandler>,
    private val metrics: OutboxMetrics,
    private val clock: Clock = Clock.systemUTC(),
    private val config: OutboxWorkerConfig = OutboxWorkerConfig(),
) {
    private val log = logger()
    private val handlersByType = handlers.associateBy { it.messageType }

    init {
        require(handlersByType.size == handlers.size) { "Only one outbox handler can be registered per message type" }
    }

    fun runOnce(): OutboxBatchResult {
        val counts = mutableMapOf<Attempt, Int>()
        for (handler in handlersByType.values) {
            if (Thread.currentThread().isInterrupted) break
            processBatch(handler, counts)
        }
        observeQueues()
        return OutboxBatchResult(
            sent = counts[Attempt.SENT] ?: 0,
            cancelled = counts[Attempt.CANCELLED] ?: 0,
            retryScheduled = counts[Attempt.RETRY_SCHEDULED] ?: 0,
            claimLost = counts[Attempt.CLAIM_LOST] ?: 0,
            processingFailed = counts[Attempt.PROCESSING_FAILED] ?: 0,
        )
    }

    private fun observeQueues() {
        for (messageType in handlersByType.keys) {
            if (Thread.currentThread().isInterrupted) return
            val now = clock.instant()
            metrics.observeQueue(messageType, outboxDAO.queueSnapshot(messageType, now), now)
        }
    }

    private fun processBatch(handler: OutboxMessageHandler, counts: MutableMap<Attempt, Int>) {
        val batchStartedAt = clock.instant()
        val claimed = outboxDAO.claim(handler.messageType, batchStartedAt, config.batchSize, LEASE_DURATION)
        var consecutiveFailures = 0

        for ((index, message) in claimed.withIndex()) {
            if (Thread.currentThread().isInterrupted) break
            if (Duration.between(batchStartedAt, clock.instant()) >= LEASE_BUDGET) {
                log.warn(
                    appendEntries(
                        mapOf(
                            "event_type" to "outbox_lease_budget_spent",
                            "message_type" to handler.messageType,
                            "unprocessed_count" to claimed.size - index,
                        ),
                    ),
                    "Stopper outbox-batch fordi lease-budsjettet er brukt opp",
                )
                break
            }

            val attempt = try {
                process(handler, message) ?: break
            } catch (e: Exception) {
                log.error(
                    appendEntries(
                        e.documentFailureFields() + mapOf(
                            "event_type" to "outbox_message_processing_failed",
                            "outbox_uuid" to message.uuid.toString(),
                            "message_type" to message.messageType,
                        ),
                    ),
                    "Behandling av outbox-melding feilet",
                )
                Attempt.PROCESSING_FAILED
            }
            counts.merge(attempt, 1, Int::plus)
            metrics.countMessage(handler.messageType, attempt.metric)
            consecutiveFailures = if (attempt.failure) consecutiveFailures + 1 else 0

            if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                log.error(
                    appendEntries(
                        mapOf(
                            "event_type" to "outbox_batch_aborted",
                            "message_type" to handler.messageType,
                            "consecutive_failure_count" to consecutiveFailures,
                        ),
                    ),
                    "Avbryter outbox-batch etter flere feil på rad",
                )
                break
            }
        }
    }

    /** Returns null when the thread is interrupted. The message then keeps its lease and is recovered later. */
    private fun process(handler: OutboxMessageHandler, message: OutboxMessage): Attempt? {
        val outcome = try {
            handler.handle(message)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } catch (e: Exception) {
            // An interrupted Kafka client throws its own exception and sets the flag.
            if (Thread.currentThread().isInterrupted) return null
            return scheduleRetry(message, e)
        }

        val completedAt = clock.instant()
        val transitioned = when (outcome) {
            OutboxResult.Sent -> outboxDAO.markSent(message.uuid, message.claimToken, completedAt)
            is OutboxResult.Cancelled ->
                outboxDAO.markCancelled(message.uuid, message.claimToken, outcome.reason, completedAt)
        }
        return when {
            !transitioned -> claimLost(message)
            outcome == OutboxResult.Sent -> Attempt.SENT
            else -> Attempt.CANCELLED
        }
    }

    private fun scheduleRetry(message: OutboxMessage, cause: Exception): Attempt {
        val failedAt = clock.instant()
        val retryAt = failedAt.plus(retryDelay(message.failureCount))
        if (!outboxDAO.recordFailure(message.uuid, message.claimToken, failedAt, retryAt)) {
            return claimLost(message)
        }
        log.warn(
            appendEntries(
                cause.documentFailureFields() + mapOf(
                    "event_type" to "outbox_message_retry_scheduled",
                    "outbox_uuid" to message.uuid.toString(),
                    "message_type" to message.messageType,
                    "failure_count" to message.failureCount + 1,
                ),
            ),
            "Sending av outbox-melding feilet. Prøver igjen senere",
        )
        return Attempt.RETRY_SCHEDULED
    }

    private fun claimLost(message: OutboxMessage): Attempt {
        log.warn(
            appendEntries(
                mapOf(
                    "event_type" to "outbox_claim_lost",
                    "outbox_uuid" to message.uuid.toString(),
                    "message_type" to message.messageType,
                ),
            ),
            "Ignorerer utfall for outbox-melding fordi en annen pod har overtatt claimen",
        )
        return Attempt.CLAIM_LOST
    }

    private fun retryDelay(previousFailures: Int): Duration {
        val exponential = INITIAL_RETRY_DELAY.multipliedBy(1L shl previousFailures.coerceIn(0, MAX_EXPONENT))
        val capped = minOf(exponential, MAX_RETRY_DELAY)
        val jitter = 1.0 - config.retryJitterRatio * Random.nextDouble()
        return Duration.ofMillis((capped.toMillis() * jitter).toLong())
    }

    private enum class Attempt(val metric: String, val failure: Boolean) {
        SENT("sent", false),
        CANCELLED("cancelled", false),
        RETRY_SCHEDULED("retry_scheduled", true),
        CLAIM_LOST("claim_lost", true),
        PROCESSING_FAILED("processing_failed", true),
    }

    private companion object {
        val LEASE_DURATION: Duration = Duration.ofMinutes(5)
        val LEASE_BUDGET: Duration = LEASE_DURATION.multipliedBy(80).dividedBy(100)
        const val MAX_CONSECUTIVE_FAILURES = 3
        val INITIAL_RETRY_DELAY: Duration = Duration.ofMinutes(1)
        val MAX_RETRY_DELAY: Duration = Duration.ofHours(1)
        const val MAX_EXPONENT = 30
    }
}
