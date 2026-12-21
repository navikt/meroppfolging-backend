package no.nav.syfo.outbox

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.extensions.ApplyExtension
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import no.nav.syfo.LocalApplication
import no.nav.syfo.whileTableIsLocked
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.dao.DuplicateKeyException
import org.springframework.dao.QueryTimeoutException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.kafka.test.context.EmbeddedKafka
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

@EmbeddedKafka
@TestConfiguration
@SpringBootTest(classes = [LocalApplication::class])
@ApplyExtension(SpringExtension::class)
class OutboxDAOTest : DescribeSpec() {
    @Autowired
    private lateinit var outboxDAO: OutboxDAO

    @Autowired
    private lateinit var jdbcTemplate: JdbcTemplate

    @Autowired
    private lateinit var transactionTemplate: TransactionTemplate

    init {
        val messageType = "TEST_MESSAGE"
        val now = Instant.parse("2026-12-08T10:00:00Z")
        val lease = Duration.ofMinutes(5)

        fun newMessage(key: String, availableAt: Instant = now) = NewOutboxMessage(
            messageType = messageType,
            dedupKey = key,
            externalRef = key,
            availableAt = availableAt,
        )

        beforeTest {
            jdbcTemplate.execute("TRUNCATE TABLE outbox")
        }

        describe("enqueue") {
            it("shares uncommitted JDBC writes with Exposed and rolls both back together") {
                transactionTemplate.executeWithoutResult { transaction ->
                    val message = newMessage("svar-1", availableAt = now.plusSeconds(60))
                    outboxDAO.enqueue(message)
                    jdbcTemplate.update(
                        "UPDATE outbox SET available_at = ? WHERE uuid = ?",
                        Timestamp.from(now),
                        message.uuid,
                    ) shouldBe 1
                    val claimed = outboxDAO.claim(messageType, now, 1, lease).single()
                    outboxDAO.recordFailure(claimed.uuid, claimed.claimToken, now, now.plusSeconds(60)) shouldBe true
                    outboxDAO.queueSnapshot(messageType, now).retryingCount shouldBe 1L
                    transaction.setRollbackOnly()
                }

                outboxDAO.queueSnapshot(messageType, now).waitingCount shouldBe 0L
            }

            it("stores one row per message type and dedup key") {
                outboxDAO.enqueue(newMessage("svar-1")) shouldBe true
                outboxDAO.enqueue(newMessage("svar-1")) shouldBe false

                outboxDAO.claim(messageType, now, 10, lease).map { it.dedupKey } shouldContainExactly listOf("svar-1")
            }

            it("does not ignore a UUID collision for a different dedup key") {
                val message = newMessage("svar-1")
                outboxDAO.enqueue(message)

                shouldThrow<DuplicateKeyException> {
                    outboxDAO.enqueue(newMessage("svar-2").copy(uuid = message.uuid))
                }
            }
        }

        describe("claim") {
            it("claims only due rows and gives them a lease") {
                outboxDAO.enqueue(newMessage("due", availableAt = now.minusSeconds(60)))
                outboxDAO.enqueue(newMessage("later", availableAt = now.plusSeconds(60)))

                val claimed = outboxDAO.claim(messageType, now, 10, lease)

                claimed.map { it.dedupKey } shouldContainExactly listOf("due")
                claimed.single().leaseUntil shouldBe now.plus(lease)
                outboxDAO.claim(messageType, now, 10, lease).shouldBeEmpty()
            }

            it("lets two replicas claim disjoint rows without waiting for each other") {
                (1..4).forEach { outboxDAO.enqueue(newMessage("svar-$it")) }
                val firstClaimed = CountDownLatch(1)
                val releaseFirst = CountDownLatch(1)
                val executor = Executors.newSingleThreadExecutor()
                try {
                    val first = executor.submit<List<OutboxMessage>> {
                        transactionTemplate.execute {
                            outboxDAO.claim(messageType, now, 2, lease).also {
                                firstClaimed.countDown()
                                releaseFirst.await(10, SECONDS)
                            }
                        }
                    }
                    firstClaimed.await(10, SECONDS) shouldBe true

                    val second = outboxDAO.claim(messageType, now, 10, lease)

                    first.isDone shouldBe false
                    releaseFirst.countDown()
                    val firstRows = first.get(10, SECONDS)
                    (firstRows + second).map { it.dedupKey } shouldContainExactlyInAnyOrder
                        listOf("svar-1", "svar-2", "svar-3", "svar-4")
                } finally {
                    releaseFirst.countDown()
                    executor.shutdownNow()
                }
            }

            it("reclaims at the lease deadline and ignores completion from the stale claim") {
                outboxDAO.enqueue(newMessage("svar-1"))
                val staleClaim = outboxDAO.claim(messageType, now, 10, lease).single()

                val newClaim = outboxDAO.claim(messageType, staleClaim.leaseUntil, 10, lease).single()

                newClaim.claimToken shouldNotBe staleClaim.claimToken
                val afterLease = staleClaim.leaseUntil.plusSeconds(1)
                outboxDAO.markSent(staleClaim.uuid, staleClaim.claimToken, afterLease) shouldBe false
                outboxDAO.markSent(newClaim.uuid, newClaim.claimToken, afterLease) shouldBe true
                outboxDAO.claim(messageType, afterLease.plus(lease).plusSeconds(1), 10, lease).shouldBeEmpty()
            }
        }

        describe("job statements") {
            listOf<Pair<String, (OutboxDAO, OutboxMessage) -> Any>>(
                "claim" to { dao, _ -> dao.claim(messageType, now, 10, lease) },
                "markSent" to { dao, message -> dao.markSent(message.uuid, message.claimToken, now) },
                "markCancelled" to { dao, message ->
                    dao.markCancelled(message.uuid, message.claimToken, OutboxCancellationReason.SOURCE_NOT_FOUND, now)
                },
                "recordFailure" to { dao, message ->
                    dao.recordFailure(message.uuid, message.claimToken, now, now.plusSeconds(60))
                },
                "queueSnapshot" to { dao, _ -> dao.queueSnapshot(messageType, now) },
            ).forEach { (statement, run) ->
                it("gives up $statement when the outbox table is locked, so the job frees the scheduler thread") {
                    val transactions = OutboxTransactions(transactionTemplate, jobQueryTimeout = Duration.ofSeconds(1))
                    val dao = OutboxDAO(transactions)
                    outboxDAO.enqueue(newMessage("svar-1"))
                    val claimed = outboxDAO.claim(messageType, now, 10, lease).single()

                    whileTableIsLocked(transactionTemplate, jdbcTemplate, "outbox") {
                        shouldThrow<QueryTimeoutException> { run(dao, claimed) }
                    }
                }
            }
        }

        describe("queueSnapshot") {
            it("counts expired claims at the lease deadline and excludes completed rows and other message types") {
                outboxDAO.enqueue(newMessage("svar-1"))
                outboxDAO.enqueue(newMessage("svar-2").copy(messageType = "OTHER"))
                val claimed = outboxDAO.claim(messageType, now, 1, lease).single()

                outboxDAO.queueSnapshot(messageType, now).expiredClaimCount shouldBe 0L
                outboxDAO.queueSnapshot(messageType, claimed.leaseUntil).expiredClaimCount shouldBe 1L

                outboxDAO.markSent(claimed.uuid, claimed.claimToken, claimed.leaseUntil)
                outboxDAO.queueSnapshot(messageType, claimed.leaseUntil) shouldBe OutboxQueueSnapshot(
                    waitingCount = 0,
                    oldestWaitingCreatedAt = null,
                    retryingCount = 0,
                    expiredClaimCount = 0,
                )
            }

            it("counts waiting rows and finds the oldest one, also while it waits for a retry") {
                outboxDAO.enqueue(newMessage("oldest"))
                outboxDAO.enqueue(newMessage("newer"))
                jdbcTemplate.update(
                    "UPDATE outbox SET created_at = ? WHERE dedup_key = ?",
                    Timestamp.from(now.minusSeconds(300)),
                    "oldest",
                )
                jdbcTemplate.update(
                    "UPDATE outbox SET created_at = ? WHERE dedup_key = ?",
                    Timestamp.from(now.minusSeconds(60)),
                    "newer",
                )
                val failed = outboxDAO.claim(messageType, now, 1, lease).single()
                outboxDAO.recordFailure(failed.uuid, failed.claimToken, now, now.plusSeconds(60)) shouldBe true

                outboxDAO.queueSnapshot(messageType, now) shouldBe OutboxQueueSnapshot(
                    waitingCount = 2,
                    oldestWaitingCreatedAt = now.minusSeconds(300),
                    retryingCount = 1,
                    expiredClaimCount = 0,
                )
            }
        }
    }
}
