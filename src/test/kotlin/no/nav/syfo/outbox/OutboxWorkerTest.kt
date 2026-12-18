package no.nav.syfo.outbox

import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import no.nav.syfo.JsonLogCapture
import no.nav.syfo.LocalApplication
import org.apache.kafka.common.errors.InterruptException
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.test.context.EmbeddedKafka
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant

@EmbeddedKafka
@TestConfiguration
@SpringBootTest(classes = [LocalApplication::class])
@ApplyExtension(SpringExtension::class)
class OutboxWorkerTest : DescribeSpec() {
    @Autowired
    private lateinit var outboxDAO: OutboxDAO

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    init {
        val messageType = "TEST_MESSAGE"
        val otherType = "OTHER_MESSAGE"
        val start = Instant.parse("2026-12-08T10:00:00Z")
        val leaseExpiresAt = start.plus(Duration.ofMinutes(5))
        val config = OutboxWorkerConfig(retryJitterRatio = 0.0)
        val clock = MutableClock(start)
        var registry = SimpleMeterRegistry()

        fun worker(vararg handlers: OutboxMessageHandler) =
            OutboxWorker(outboxDAO, handlers.toList(), OutboxMetrics(registry), clock, config)

        fun enqueue(vararg keys: String, type: String = messageType) = keys.forEach {
            outboxDAO.enqueue(NewOutboxMessage(type, dedupKey = it, externalRef = it, availableAt = start))
        }

        fun gauge(name: String) = registry.get(name).tag("message_type", messageType).gauge().value()

        beforeTest {
            jdbcTemplate.execute("TRUNCATE TABLE outbox")
            clock.now = start
            registry = SimpleMeterRegistry()
        }

        describe("technical failures") {
            it("retries a failing message with a growing delay until it is sent, without logging the failure text") {
                enqueue("svar-1")
                val attempts = mutableListOf<Instant>()
                val worker = worker(
                    FakeHandler(messageType) {
                        attempts += clock.instant()
                        if (attempts.size <= 2) throw IllegalStateException("12345678910 PRIVATE_ANSWER")
                        OutboxResult.Sent
                    },
                )

                JsonLogCapture(OutboxWorker::class.java).use { logs ->
                    worker.runOnce().retryScheduled shouldBe 1
                    clock.now = start.plusSeconds(59)
                    worker.runOnce().processed shouldBe 0
                    clock.now = start.plusSeconds(60)
                    worker.runOnce().retryScheduled shouldBe 1
                    clock.now = start.plusSeconds(179)
                    worker.runOnce().processed shouldBe 0
                    clock.now = start.plusSeconds(180)
                    worker.runOnce().sent shouldBe 1

                    attempts shouldContainExactly listOf(start, start.plusSeconds(60), start.plusSeconds(180))
                    logs.events().map { it["event_type"].asString() } shouldContainExactly
                        listOf("outbox_message_retry_scheduled", "outbox_message_retry_scheduled")
                    logs.text() shouldNotContain "12345678910"
                    logs.text() shouldNotContain "PRIVATE_ANSWER"
                }
                registry.get("meroppfolging_backend_outbox_messages")
                    .tags("message_type", messageType, "result", "retry_scheduled")
                    .counter().count() shouldBe 2.0
            }

            it("keeps processing after a failure and counts all message types once per run") {
                enqueue("fails", "ok-1", "ok-2")
                enqueue("cancel", type = otherType)
                val handled = mutableListOf<String>()
                val worker = worker(
                    FakeHandler(messageType) { message ->
                        handled += message.dedupKey
                        if (message.dedupKey == "fails") throw IllegalStateException("boom")
                        OutboxResult.Sent
                    },
                    FakeHandler(otherType) { OutboxResult.Cancelled(OutboxCancellationReason.SOURCE_NOT_FOUND) },
                )

                worker.runOnce() shouldBe OutboxBatchResult(sent = 2, cancelled = 1, retryScheduled = 1)
                handled shouldContainExactlyInAnyOrder listOf("fails", "ok-1", "ok-2")
                worker.runOnce() shouldBe OutboxBatchResult()
            }

            it("aborts the batch after three consecutive failures and leaves the rest for lease recovery") {
                enqueue("svar-1", "svar-2", "svar-3", "svar-4", "svar-5")
                var calls = 0
                val worker = worker(
                    FakeHandler(messageType) {
                        calls++
                        throw IllegalStateException("Kafka is unavailable")
                    },
                )

                worker.runOnce().retryScheduled shouldBe 3

                calls shouldBe 3
                outboxDAO.queueSnapshot(messageType, leaseExpiresAt).expiredClaimCount shouldBe 2
            }
        }

        describe("lease budget") {
            it("stops starting messages when the lease budget is spent") {
                enqueue("svar-1", "svar-2", "svar-3", "svar-4")
                val worker = worker(
                    FakeHandler(messageType) {
                        clock.now = clock.now.plus(Duration.ofMinutes(2))
                        OutboxResult.Sent
                    },
                )

                worker.runOnce().sent shouldBe 2
            }
        }

        describe("queue metrics") {
            it("reports waiting messages, the age of the oldest one and messages with technical failures") {
                enqueue("svar-1", "svar-2")
                jdbcTemplate.update("UPDATE outbox SET created_at = ?", Timestamp.from(start))
                clock.now = start.plusSeconds(90)
                val worker = OutboxWorker(
                    outboxDAO,
                    listOf(FakeHandler(messageType) { throw IllegalStateException("Kafka is unavailable") }),
                    OutboxMetrics(registry),
                    clock,
                    config.copy(batchSize = 1),
                )

                worker.runOnce()

                gauge("meroppfolging_backend_outbox_waiting") shouldBe 2.0
                gauge("meroppfolging_backend_outbox_oldest_waiting_age_seconds") shouldBe 90.0
                gauge("meroppfolging_backend_outbox_retrying") shouldBe 1.0
            }
        }

        describe("interruption") {
            data class Interruption(val trigger: String, val sent: Int, val onHandle: () -> OutboxResult)

            listOf(
                Interruption("the handler is interrupted", sent = 0) { throw InterruptedException() },
                Interruption("the Kafka client is interrupted", sent = 0) {
                    throw InterruptException("Kafka client was interrupted")
                },
                Interruption("the thread is interrupted after a send", sent = 1) {
                    Thread.currentThread().interrupt()
                    OutboxResult.Sent
                },
            ).forEach { case ->
                it("stops at once when ${case.trigger} and leaves the claimed messages for lease recovery") {
                    enqueue("svar-1", "svar-2")
                    enqueue("other-1", type = otherType)
                    var calls = 0
                    var otherCalls = 0
                    val worker = worker(
                        FakeHandler(messageType) {
                            calls++
                            case.onHandle()
                        },
                        FakeHandler(otherType) {
                            otherCalls++
                            OutboxResult.Sent
                        },
                    )

                    val result = try {
                        worker.runOnce()
                    } finally {
                        Thread.interrupted()
                    }

                    result shouldBe OutboxBatchResult(sent = case.sent)
                    calls shouldBe 1
                    otherCalls shouldBe 0
                    registry.find("meroppfolging_backend_outbox_waiting").gauge().shouldBeNull()
                    val snapshot = outboxDAO.queueSnapshot(messageType, leaseExpiresAt)
                    snapshot.expiredClaimCount shouldBe 2L - case.sent
                    snapshot.retryingCount shouldBe 0
                    outboxDAO.queueSnapshot(otherType, leaseExpiresAt).expiredClaimCount shouldBe 0
                }
            }
        }
    }
}

private class FakeHandler(override val messageType: String, private val onHandle: (OutboxMessage) -> OutboxResult,) :
    OutboxMessageHandler {
    override fun handle(message: OutboxMessage): OutboxResult = onHandle(message)
}
