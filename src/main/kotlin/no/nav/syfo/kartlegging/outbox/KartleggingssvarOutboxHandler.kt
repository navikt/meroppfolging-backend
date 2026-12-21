package no.nav.syfo.kartlegging.outbox

import net.logstash.logback.marker.Markers.appendEntries
import no.nav.syfo.config.kafka.jacksonMapper
import no.nav.syfo.kartlegging.database.KartleggingssporsmalDAO
import no.nav.syfo.kartlegging.domain.StoredKartleggingssporsmal
import no.nav.syfo.kartlegging.kafka.KARTLEGGINGSSVAR_MELDING_SEND_TIMEOUT
import no.nav.syfo.kartlegging.kafka.KartleggingssvarMelding
import no.nav.syfo.logger
import no.nav.syfo.outbox.OutboxCancellationReason
import no.nav.syfo.outbox.OutboxMessage
import no.nav.syfo.outbox.OutboxMessageHandler
import no.nav.syfo.outbox.OutboxResult
import org.apache.kafka.clients.producer.ProducerRecord
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit

const val KARTLEGGINGSSVAR_V2_TOPIC = "team-esyfo.kartleggingssporsmal-svar-v2"

@Component
class KartleggingssvarOutboxHandler(
    private val kartleggingssporsmalDAO: KartleggingssporsmalDAO,
    private val kafkaTemplate: KafkaTemplate<String, KartleggingssvarMelding>,
    private val sendTimeout: Duration = KARTLEGGINGSSVAR_MELDING_SEND_TIMEOUT,
) : OutboxMessageHandler {
    private val log = logger()
    private val jsonMapper = jacksonMapper()

    override val messageType = KARTLEGGINGSSVAR_MESSAGE_TYPE

    override fun handle(message: OutboxMessage): OutboxResult {
        val svar = kartleggingssporsmalDAO.getStoredKartleggingssporsmal(UUID.fromString(message.externalRef))
        if (svar == null) {
            log.warn(
                appendEntries(
                    mapOf(
                        "event_type" to "outbox_message_cancelled",
                        "outbox_uuid" to message.uuid.toString(),
                        "message_type" to message.messageType,
                        "cancellation_reason" to OutboxCancellationReason.SOURCE_NOT_FOUND.name,
                    ),
                ),
                "Publiserer ikke kartleggingssvar fordi svaret ikke finnes lenger",
            )
            return OutboxResult.Cancelled(OutboxCancellationReason.SOURCE_NOT_FOUND)
        }

        // One budget covers both the time send() blocks and the wait for the acknowledgement.
        val deadline = System.nanoTime() + sendTimeout.toNanos()
        kafkaTemplate.send(ProducerRecord(KARTLEGGINGSSVAR_V2_TOPIC, svar.uuid.toString(), svar.toMelding()))
            .get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
        return OutboxResult.Sent
    }

    // The snapshot is sent as stored. Rebuilding it from FormSnapshot would give old answers fields they never had.
    private fun StoredKartleggingssporsmal.toMelding() = KartleggingssvarMelding(
        svarId = uuid,
        kandidatId = kandidatId,
        personident = fnr,
        createdAt = createdAt,
        formSnapshot = jsonMapper.readTree(formSnapshotJson),
    )
}
