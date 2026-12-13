package no.nav.syfo.kartlegging.kafka

import no.nav.syfo.config.kafka.KafkaConfig
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.producer.ProducerConfig
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.annotation.EnableKafka
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory
import org.springframework.kafka.core.ConsumerFactory
import org.springframework.kafka.core.DefaultKafkaConsumerFactory
import org.springframework.kafka.core.DefaultKafkaProducerFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.core.ProducerFactory
import org.springframework.kafka.listener.ContainerProperties
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.kafka.support.ProducerListener
import org.springframework.util.backoff.FixedBackOff
import org.springframework.util.backoff.FixedBackOff.UNLIMITED_ATTEMPTS
import java.time.Duration

// An outbox message normally takes at most 45 s: the lookup and the status update (10 s each,
// OUTBOX_JOB_QUERY_TIMEOUT) and the send with its acknowledgement (25 s in total). The worker starts no message in
// the last minute of its 5-minute lease, so another replica does not take over a message in flight. If the connection
// pool is exhausted, each database call can also wait up to 30 s for a connection (Hikari's default). A message can
// then outlive its lease and be sent twice. Consumers remove duplicates by svarId.
internal const val KARTLEGGINGSSVAR_MELDING_MAX_BLOCK_MS = 5_000
internal const val KARTLEGGINGSSVAR_MELDING_REQUEST_TIMEOUT_MS = 10_000
internal const val KARTLEGGINGSSVAR_MELDING_DELIVERY_TIMEOUT_MS = 20_000
internal val KARTLEGGINGSSVAR_MELDING_SEND_TIMEOUT: Duration = Duration.ofSeconds(25)

@EnableKafka
@Configuration
class KartleggingKafkaConfig(private val kafkaConfig: KafkaConfig,) {
    @Bean
    fun kartleggingSvarProducerFactory() = DefaultKafkaProducerFactory<String, KartleggingssvarEvent>(
        kafkaConfig.commonKafkaAivenProducerConfig(),
    )

    @Bean
    fun kartleggingSvarKafkaTemplate(producerFactory: ProducerFactory<String, KartleggingssvarEvent>) =
        KafkaTemplate(producerFactory)

    @Bean
    fun kartleggingssvarMeldingProducerFactory() = DefaultKafkaProducerFactory<String, KartleggingssvarMelding>(
        kafkaConfig.commonKafkaAivenProducerConfig() + mapOf(
            ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG to true,
            ProducerConfig.MAX_BLOCK_MS_CONFIG to KARTLEGGINGSSVAR_MELDING_MAX_BLOCK_MS,
            ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG to KARTLEGGINGSSVAR_MELDING_REQUEST_TIMEOUT_MS,
            ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG to KARTLEGGINGSSVAR_MELDING_DELIVERY_TIMEOUT_MS,
        ),
    )

    @Bean
    fun kartleggingssvarMeldingKafkaTemplate(producerFactory: ProducerFactory<String, KartleggingssvarMelding>) =
        KafkaTemplate(producerFactory).apply {
            // The default listener logs the key, the start of the message and the error text when a send fails.
            // The outbox worker logs the failure instead, without them.
            setProducerListener(object : ProducerListener<String, KartleggingssvarMelding> {})
        }

    @Bean
    fun kandidatConsumerFactory(): ConsumerFactory<String, String> {
        val config = kafkaConfig.commonKafkaAivenConsumerConfig().toMutableMap().apply {
            put(ConsumerConfig.GROUP_ID_CONFIG, "meroppfolging-backend-kartlegging-kandidat")
            put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, "100")
        }
        return DefaultKafkaConsumerFactory(config)
    }

    @Bean
    fun kandidatKafkaListenerContainerFactory(): ConcurrentKafkaListenerContainerFactory<String, String> {
        val factory = ConcurrentKafkaListenerContainerFactory<String, String>()
        factory.setConsumerFactory(kandidatConsumerFactory())
        factory.containerProperties.ackMode = ContainerProperties.AckMode.MANUAL
        factory.setBatchListener(true)
        // try again every 30 seconds indefinitely
        factory.setCommonErrorHandler(
            DefaultErrorHandler(
                FixedBackOff(30000L, UNLIMITED_ATTEMPTS)
            )
        )
        return factory
    }
}
