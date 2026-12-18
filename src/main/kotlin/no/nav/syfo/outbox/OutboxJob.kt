package no.nav.syfo.outbox

import net.logstash.logback.marker.Markers.appendEntries
import no.nav.syfo.documentFailureFields
import no.nav.syfo.logger
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.TimeUnit

@Component
class OutboxJob(private val outboxWorker: OutboxWorker) {
    private val log = logger()

    @Scheduled(initialDelay = 1, fixedDelay = 1, timeUnit = TimeUnit.MINUTES)
    fun run() {
        val result = try {
            outboxWorker.runOnce()
        } catch (e: Exception) {
            log.error(
                appendEntries(e.documentFailureFields() + mapOf("event_type" to "outbox_job_failed")),
                "Outbox-jobben feilet",
            )
            return
        }
        if (result.processed == 0) return
        log.info(
            appendEntries(
                mapOf(
                    "event_type" to "outbox_batch_processed",
                    "sent" to result.sent,
                    "cancelled" to result.cancelled,
                    "retry_scheduled" to result.retryScheduled,
                    "claim_lost" to result.claimLost,
                    "processing_failed" to result.processingFailed,
                ),
            ),
            "Behandlet outbox-meldinger: ${result.sent} sendt, ${result.cancelled} kansellert, " +
                "${result.retryScheduled} planlagt på nytt, ${result.claimLost} tapte claims, " +
                "${result.processingFailed} feil",
        )
    }
}
