package no.nav.syfo.outbox

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private const val PREFIX = "meroppfolging_backend_outbox"

/**
 * Every replica observes the same queue, so dashboards must take the max of the queue gauges per message type,
 * never the sum, and only from replicas with a recent last-success timestamp. A replica whose observation fails keeps
 * its previous values. The message counter counts attempts per replica and is summed.
 */
@Component
class OutboxMetrics(private val registry: MeterRegistry) {
    private val queues = ConcurrentHashMap<String, QueueGauges>()

    fun observeQueue(messageType: String, snapshot: OutboxQueueSnapshot, now: Instant) {
        queues.computeIfAbsent(messageType, ::registerGauges).apply {
            waiting.set(snapshot.waitingCount)
            oldestWaitingAgeSeconds.set(
                snapshot.oldestWaitingCreatedAt?.let { Duration.between(it, now).seconds.coerceAtLeast(0) } ?: 0,
            )
            retrying.set(snapshot.retryingCount)
            expiredClaims.set(snapshot.expiredClaimCount)
            // Set last, so a fresh timestamp never accompanies values from an older observation.
            lastSuccessTimestampSeconds.set(now.epochSecond)
        }
    }

    fun countMessage(messageType: String, result: String) {
        registry.counter("${PREFIX}_messages", "message_type", messageType, "result", result).increment()
    }

    private fun registerGauges(messageType: String) = QueueGauges().also {
        gauge("waiting", "Outbox messages that are not sent or cancelled yet", messageType, it.waiting)
        gauge(
            "oldest_waiting_age_seconds",
            "Time since the oldest waiting outbox message was stored",
            messageType,
            it.oldestWaitingAgeSeconds,
        )
        gauge("retrying", "Waiting outbox messages with technical failures", messageType, it.retrying)
        gauge("expired_claims", "Claimed outbox messages with an expired lease", messageType, it.expiredClaims)
        gauge(
            "queue_snapshot_last_success_timestamp_seconds",
            "Unix time of the last successful outbox queue observation",
            messageType,
            it.lastSuccessTimestampSeconds,
        )
    }

    private fun gauge(name: String, description: String, messageType: String, value: AtomicLong) {
        Gauge.builder("${PREFIX}_$name", value) { it.get().toDouble() }
            .description(description)
            .tag("message_type", messageType)
            .register(registry)
    }

    private class QueueGauges(
        val waiting: AtomicLong = AtomicLong(),
        val oldestWaitingAgeSeconds: AtomicLong = AtomicLong(),
        val retrying: AtomicLong = AtomicLong(),
        val expiredClaims: AtomicLong = AtomicLong(),
        val lastSuccessTimestampSeconds: AtomicLong = AtomicLong(),
    )
}
