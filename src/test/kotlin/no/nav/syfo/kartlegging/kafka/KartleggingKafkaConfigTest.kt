package no.nav.syfo.kartlegging.kafka

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import no.nav.syfo.JsonLogCapture
import no.nav.syfo.config.kafka.JacksonKafkaSerializer
import no.nav.syfo.config.kafka.jacksonMapper
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.StringSerializer
import org.springframework.kafka.core.DefaultKafkaProducerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.LoggingProducerListener
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

class KartleggingKafkaConfigTest :
    DescribeSpec({
        describe("kartleggingssvarMeldingKafkaTemplate") {
            it("logs nothing when a send fails, so no key, content or error text reaches the logs") {
                val unreachableBroker = DefaultKafkaProducerFactory<String, KartleggingssvarMelding>(
                    mapOf(
                        ProducerConfig.BOOTSTRAP_SERVERS_CONFIG to "localhost:1",
                        ProducerConfig.MAX_BLOCK_MS_CONFIG to 500,
                        ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG to StringSerializer::class.java,
                        ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG to JacksonKafkaSerializer::class.java,
                    ),
                )
                val template = KartleggingKafkaConfig(mockk()).kartleggingssvarMeldingKafkaTemplate(unreachableBroker)
                val melding = KartleggingssvarMelding(
                    svarId = UUID.randomUUID(),
                    kandidatId = UUID.randomUUID(),
                    personident = "12345678910",
                    createdAt = Instant.parse("2026-03-01T10:15:30Z"),
                    formSnapshot = jacksonMapper().readTree("""{"fieldSnapshots":[{"value":"PRIVATE_ANSWER"}]}"""),
                )

                try {
                    JsonLogCapture(LoggingProducerListener::class.java, KafkaTemplate::class.java).use { logs ->
                        val result = runCatching {
                            template.send(ProducerRecord("topic", melding.svarId.toString(), melding))
                                .get(10, TimeUnit.SECONDS)
                        }

                        result.isFailure shouldBe true
                        logs.events().shouldBeEmpty()
                    }
                } finally {
                    unreachableBroker.destroy()
                }
            }
        }
    })
