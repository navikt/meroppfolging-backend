package no.nav.syfo.kartlegging.outbox

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import no.nav.syfo.LocalApplication
import no.nav.syfo.config.kafka.jacksonMapper
import no.nav.syfo.kartlegging.database.KartleggingssporsmalDAO
import no.nav.syfo.kartlegging.domain.PersistedKartleggingssporsmal
import no.nav.syfo.kartlegging.domain.formsnapshot.FormSnapshot
import no.nav.syfo.kartlegging.domain.formsnapshot.jsonToFormSnapshot
import no.nav.syfo.kartlegging.kafka.KartleggingssvarMelding
import no.nav.syfo.outbox.MutableClock
import no.nav.syfo.outbox.OutboxBatchResult
import no.nav.syfo.outbox.OutboxDAO
import no.nav.syfo.outbox.OutboxJob
import no.nav.syfo.outbox.OutboxMetrics
import no.nav.syfo.outbox.OutboxWorker
import no.nav.syfo.outbox.OutboxWorkerConfig
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.serialization.StringDeserializer
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.support.SendResult
import org.springframework.kafka.test.EmbeddedKafkaBroker
import org.springframework.kafka.test.context.EmbeddedKafka
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeoutException

@EmbeddedKafka
@TestConfiguration
@SpringBootTest(classes = [LocalApplication::class])
@ApplyExtension(SpringExtension::class)
class KartleggingssvarOutboxHandlerTest : DescribeSpec() {
    @Autowired
    private lateinit var outboxJob: OutboxJob

    @Autowired
    private lateinit var outboxDAO: OutboxDAO

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var embeddedKafka: EmbeddedKafkaBroker

    @Autowired
    private lateinit var kartleggingssporsmalDAO: KartleggingssporsmalDAO

    @Autowired
    private lateinit var kafkaTemplate: KafkaTemplate<String, KartleggingssvarMelding>

    init {
        val jsonMapper = jacksonMapper()
        val fnr = "12345678910"

        // Synthetic snapshot without wasRequired. Rebuilding it from FormSnapshot would add the field, so the test shows
        // that the handler sends the snapshot exactly as stored.
        val storedFormSnapshot = """
            {
              "formIdentifier": "kartleggingsporsmal",
              "formSemanticVersion": "1.0.0",
              "formSnapshotVersion": "1.0.0",
              "fieldSnapshots": [
                {
                  "fieldId": "tilbakeTilJobbenHvorSannsynligFlervalg",
                  "fieldType": "RADIO_GROUP",
                  "label": "Synthetic question",
                  "description": null,
                  "sectionId": null,
                  "options": [
                    { "optionId": "1a", "optionLabel": "Synthetic option A", "wasSelected": false },
                    { "optionId": "1c", "optionLabel": "Synthetic option C", "wasSelected": true }
                  ]
                },
                {
                  "fieldId": "tilbakeTilJobbenUsikkerBegrunnelse",
                  "fieldType": "TEXT",
                  "label": "Synthetic free text question",
                  "description": null,
                  "sectionId": null,
                  "value": "Synthetic free text"
                }
              ],
              "sections": null
            }
        """.trimIndent()

        fun storeAnswer(svarId: UUID, kandidatId: UUID, createdAt: Instant): PersistedKartleggingssporsmal {
            jdbcTemplate.update(
                "INSERT INTO KARTLEGGINGSPORSMAL (uuid, fnr, kandidat_id, form_snapshot, created_at) " +
                    "VALUES (?, ?, ?, ?::jsonb, ?)",
                svarId,
                fnr,
                kandidatId,
                storedFormSnapshot,
                Timestamp.from(createdAt),
            )
            return PersistedKartleggingssporsmal(
                uuid = svarId,
                fnr = fnr,
                kandidatId = kandidatId,
                formSnapshot = FormSnapshot.jsonToFormSnapshot(storedFormSnapshot),
                createdAt = createdAt,
            )
        }

        fun storeAnswerWithOutboxRow(svarId: UUID, kandidatId: UUID, createdAt: Instant) {
            outboxDAO.enqueue(storeAnswer(svarId, kandidatId, createdAt).toKartleggingssvarOutboxMessage())
        }

        fun consumeRecord(key: String): ConsumerRecord<String, String> = KafkaConsumer<String, String>(
            mapOf(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG to embeddedKafka.brokersAsString,
                ConsumerConfig.GROUP_ID_CONFIG to "test-${UUID.randomUUID()}",
                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG to "earliest",
                ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG to StringDeserializer::class.java,
                ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG to StringDeserializer::class.java,
            ),
        ).use { consumer ->
            consumer.subscribe(listOf(KARTLEGGINGSSVAR_V2_TOPIC))
            val deadline = Instant.now().plusSeconds(15)
            while (Instant.now().isBefore(deadline)) {
                consumer.poll(Duration.ofMillis(500)).firstOrNull { it.key() == key }?.let { return it }
            }
            error("Found no record with the expected key on $KARTLEGGINGSSVAR_V2_TOPIC")
        }

        beforeSpec {
            embeddedKafka.addTopicsWithResults(KARTLEGGINGSSVAR_V2_TOPIC)
        }

        beforeTest {
            jdbcTemplate.execute("TRUNCATE TABLE outbox")
            jdbcTemplate.execute("TRUNCATE TABLE KARTLEGGINGSPORSMAL CASCADE")
        }

        describe("publishing kartleggingssvar") {
            it("backfills missing answers without requeueing answers already sent") {
                val createdAt = Instant.parse("2026-03-01T10:15:30.123456Z")
                val sentId = UUID.randomUUID()
                storeAnswerWithOutboxRow(sentId, UUID.randomUUID(), createdAt.plusSeconds(1))
                outboxJob.run()
                val missing = storeAnswer(UUID.randomUUID(), UUID.randomUUID(), createdAt)

                fun readyRowId() = jdbcTemplate.queryForObject(
                    "SELECT uuid FROM outbox WHERE external_ref = ? AND status = 'READY' AND payload = '{}'::jsonb",
                    UUID::class.java,
                    missing.uuid.toString(),
                )

                val sql = ClassPathResource("db/migration/V1_24__backfill_kartleggingssvar_outbox.sql")
                    .getContentAsString(Charsets.UTF_8)
                jdbcTemplate.execute(sql)
                val rowId = readyRowId()
                jdbcTemplate.execute(sql)

                readyRowId() shouldBe rowId
                jdbcTemplate.queryForObject(
                    "SELECT status FROM outbox WHERE external_ref = ?",
                    String::class.java,
                    sentId.toString(),
                ) shouldBe "SENT"
                val row = outboxDAO.claim(KARTLEGGINGSSVAR_MESSAGE_TYPE, createdAt, 10, Duration.ofMinutes(5)).single()
                row.dedupKey shouldBe missing.uuid.toString()
                row.externalRef shouldBe missing.uuid.toString()
                row.availableAt shouldBe createdAt
            }

            it("publishes the answer with its original form snapshot when the outbox job runs") {
                val svarId = UUID.randomUUID()
                val kandidatId = UUID.randomUUID()
                storeAnswerWithOutboxRow(svarId, kandidatId, Instant.parse("2026-03-01T10:15:30.123456Z"))

                outboxJob.run()

                jdbcTemplate.queryForObject(
                    "SELECT status FROM outbox WHERE external_ref = ?",
                    String::class.java,
                    svarId.toString(),
                ) shouldBe "SENT"
                val message = jsonMapper.readTree(consumeRecord(key = svarId.toString()).value())
                message.propertyNames() shouldContainExactlyInAnyOrder
                    listOf("svarId", "kandidatId", "personident", "createdAt", "formSnapshot")
                message["svarId"].asString() shouldBe svarId.toString()
                message["kandidatId"].asString() shouldBe kandidatId.toString()
                message["personident"].asString() shouldBe fnr
                message["createdAt"].asString() shouldBe "2026-03-01T10:15:30.123456Z"
                jsonMapper.convertValue(message["formSnapshot"], Map::class.java) shouldBe
                    jsonMapper.readValue(storedFormSnapshot, Map::class.java)
            }

            it("sends the answer again with a growing delay after failed sends until it is delivered") {
                val svarId = UUID.randomUUID()
                storeAnswerWithOutboxRow(svarId, UUID.randomUUID(), Instant.parse("2026-03-01T10:15:30Z"))
                var sendAttempts = 0
                val brokerFailsTwice = mockk<KafkaTemplate<String, KartleggingssvarMelding>>()
                every { brokerFailsTwice.send(any<ProducerRecord<String, KartleggingssvarMelding>>()) } answers {
                    if (++sendAttempts <= 2) {
                        CompletableFuture.failedFuture<SendResult<String, KartleggingssvarMelding>>(
                            KafkaException("Synthetic broker failure"),
                        )
                    } else {
                        kafkaTemplate.send(firstArg<ProducerRecord<String, KartleggingssvarMelding>>())
                    }
                }
                val start = Instant.parse("2026-12-08T10:00:00Z")
                val clock = MutableClock(start)
                val worker = OutboxWorker(
                    outboxDAO,
                    listOf(KartleggingssvarOutboxHandler(kartleggingssporsmalDAO, brokerFailsTwice)),
                    OutboxMetrics(SimpleMeterRegistry()),
                    clock,
                    OutboxWorkerConfig(retryJitterRatio = 0.0),
                )

                worker.runOnce() shouldBe OutboxBatchResult(retryScheduled = 1)
                clock.now = start.plusSeconds(59)
                worker.runOnce() shouldBe OutboxBatchResult()
                clock.now = start.plusSeconds(60)
                worker.runOnce() shouldBe OutboxBatchResult(retryScheduled = 1)
                clock.now = start.plusSeconds(179)
                worker.runOnce() shouldBe OutboxBatchResult()
                clock.now = start.plusSeconds(180)
                worker.runOnce() shouldBe OutboxBatchResult(sent = 1)

                sendAttempts shouldBe 3
                consumeRecord(key = svarId.toString()).key() shouldBe svarId.toString()
            }

            it("stops waiting for Kafka when the send budget is spent, also counting the time send() blocks") {
                storeAnswerWithOutboxRow(UUID.randomUUID(), UUID.randomUUID(), Instant.parse("2026-03-01T10:15:30Z"))
                val slowBroker = mockk<KafkaTemplate<String, KartleggingssvarMelding>>()
                every { slowBroker.send(any<ProducerRecord<String, KartleggingssvarMelding>>()) } answers {
                    Thread.sleep(2_000)
                    CompletableFuture()
                }
                val handler = KartleggingssvarOutboxHandler(
                    kartleggingssporsmalDAO,
                    slowBroker,
                    sendTimeout = Duration.ofSeconds(2),
                )
                val message = outboxDAO.claim(KARTLEGGINGSSVAR_MESSAGE_TYPE, Instant.now(), 1, Duration.ofMinutes(5))
                    .single()

                val startedAt = System.nanoTime()
                shouldThrow<TimeoutException> { handler.handle(message) }

                Duration.ofNanos(System.nanoTime() - startedAt) shouldBeLessThan Duration.ofSeconds(3)
            }

            it("cancels the message for good when the answer was deleted before publishing") {
                val svarId = UUID.randomUUID()
                storeAnswerWithOutboxRow(svarId, UUID.randomUUID(), Instant.parse("2026-03-01T10:15:30Z"))
                jdbcTemplate.update("DELETE FROM KARTLEGGINGSPORSMAL WHERE uuid = ?", svarId)
                val start = Instant.parse("2026-12-08T10:00:00Z")
                val clock = MutableClock(start)
                val worker = OutboxWorker(
                    outboxDAO,
                    listOf(KartleggingssvarOutboxHandler(kartleggingssporsmalDAO, kafkaTemplate)),
                    OutboxMetrics(SimpleMeterRegistry()),
                    clock,
                )

                worker.runOnce() shouldBe OutboxBatchResult(cancelled = 1)
                clock.now = start.plus(Duration.ofMinutes(5)).plusSeconds(1)
                worker.runOnce() shouldBe OutboxBatchResult()
                jdbcTemplate.queryForMap(
                    "SELECT status, cancellation_reason FROM outbox WHERE external_ref = ?",
                    svarId.toString(),
                ).values.toList() shouldBe listOf("CANCELLED", "SOURCE_NOT_FOUND")
            }
        }
    }
}
