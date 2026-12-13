package no.nav.syfo.outbox

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Repository
class OutboxDAO(
    private val jdbcTemplate: NamedParameterJdbcTemplate,
    jobQueryTimeout: Duration = OUTBOX_JOB_QUERY_TIMEOUT,
) {
    private val jobJdbcTemplate = jdbcTemplate.withQueryTimeout(jobQueryTimeout)

    /**
     * Uses the caller's transaction, so the row is committed or rolled back together with the
     * domain change. It runs on the caller's thread, so the job's deadline does not apply.
     * Returns false when the message type and dedup key already exist.
     */
    fun enqueue(message: NewOutboxMessage): Boolean = jdbcTemplate.update(
        """
        INSERT INTO outbox (uuid, message_type, dedup_key, external_ref, payload, available_at)
        VALUES (:uuid, :message_type, :dedup_key, :external_ref, '{}'::jsonb, :available_at)
        ON CONFLICT (message_type, dedup_key) DO NOTHING
        """.trimIndent(),
        mapOf(
            "uuid" to message.uuid,
            "message_type" to message.messageType,
            "dedup_key" to message.dedupKey,
            "external_ref" to message.externalRef,
            "available_at" to message.availableAt.atUtc(),
        ),
    ) == 1

    /**
     * Claims due rows and rows with an expired lease in one statement. SKIP LOCKED lets replicas
     * claim disjoint rows without waiting for each other.
     */
    fun claim(messageType: String, now: Instant, limit: Int, leaseDuration: Duration): List<OutboxMessage> {
        require(limit > 0) { "limit must be greater than zero" }
        require(leaseDuration > Duration.ZERO) { "leaseDuration must be positive" }

        return jobJdbcTemplate.query(
            """
            WITH candidates AS MATERIALIZED (
                SELECT uuid
                FROM outbox
                WHERE message_type = :message_type
                  AND (
                      (status = 'READY' AND available_at <= :now)
                      OR (status = 'CLAIMED' AND lease_until <= :now)
                  )
                ORDER BY available_at, created_at, uuid
                LIMIT :limit
                FOR UPDATE SKIP LOCKED
            )
            UPDATE outbox
            SET status = 'CLAIMED',
                claim_token = :claim_token,
                lease_until = :lease_until
            FROM candidates
            WHERE outbox.uuid = candidates.uuid
            RETURNING outbox.uuid, outbox.message_type, outbox.dedup_key, outbox.external_ref,
                outbox.available_at, outbox.created_at, outbox.failure_count, outbox.claim_token,
                outbox.lease_until
            """.trimIndent(),
            mapOf(
                "message_type" to messageType,
                "now" to now.atUtc(),
                "limit" to limit,
                "claim_token" to UUID.randomUUID(),
                "lease_until" to now.plus(leaseDuration).atUtc(),
            ),
        ) { rs, _ -> rs.toOutboxMessage() }
            .sortedWith(compareBy({ it.availableAt }, { it.createdAt }, { it.uuid.toString() }))
    }

    fun markSent(uuid: UUID, claimToken: UUID, completedAt: Instant): Boolean = jobJdbcTemplate.update(
        """
        UPDATE outbox
        SET status = 'SENT',
            completed_at = :completed_at,
            claim_token = NULL,
            lease_until = NULL
        WHERE uuid = :uuid AND status = 'CLAIMED' AND claim_token = :claim_token
        """.trimIndent(),
        mapOf("uuid" to uuid, "claim_token" to claimToken, "completed_at" to completedAt.atUtc()),
    ) == 1

    fun markCancelled(uuid: UUID, claimToken: UUID, reason: OutboxCancellationReason, completedAt: Instant,): Boolean =
        jobJdbcTemplate.update(
            """
            UPDATE outbox
            SET status = 'CANCELLED',
                cancellation_reason = :cancellation_reason,
                completed_at = :completed_at,
                claim_token = NULL,
                lease_until = NULL
            WHERE uuid = :uuid AND status = 'CLAIMED' AND claim_token = :claim_token
            """.trimIndent(),
            mapOf(
                "uuid" to uuid,
                "claim_token" to claimToken,
                "cancellation_reason" to reason.name,
                "completed_at" to completedAt.atUtc(),
            ),
        ) == 1

    fun recordFailure(uuid: UUID, claimToken: UUID, failedAt: Instant, retryAt: Instant): Boolean =
        jobJdbcTemplate.update(
            """
            UPDATE outbox
            SET status = 'READY',
                failure_count = failure_count + 1,
                last_failure_at = :failed_at,
                available_at = :retry_at,
                claim_token = NULL,
                lease_until = NULL
            WHERE uuid = :uuid AND status = 'CLAIMED' AND claim_token = :claim_token
            """.trimIndent(),
            mapOf(
                "uuid" to uuid,
                "claim_token" to claimToken,
                "failed_at" to failedAt.atUtc(),
                "retry_at" to retryAt.atUtc(),
            ),
        ) == 1

    fun queueSnapshot(messageType: String, now: Instant): OutboxQueueSnapshot = jobJdbcTemplate.query(
        """
        SELECT
            count(*) AS waiting_count,
            min(created_at) AS oldest_waiting_created_at,
            count(*) FILTER (WHERE failure_count > 0) AS retrying_count,
            count(*) FILTER (WHERE status = 'CLAIMED' AND lease_until <= :now) AS expired_claim_count
        FROM outbox
        WHERE message_type = :message_type AND status IN ('READY', 'CLAIMED')
        """.trimIndent(),
        mapOf("message_type" to messageType, "now" to now.atUtc()),
    ) { rs, _ ->
        OutboxQueueSnapshot(
            waitingCount = rs.getLong("waiting_count"),
            oldestWaitingCreatedAt = rs.getObject("oldest_waiting_created_at", OffsetDateTime::class.java)?.toInstant(),
            retryingCount = rs.getLong("retrying_count"),
            expiredClaimCount = rs.getLong("expired_claim_count"),
        )
    }.single()

    private fun ResultSet.toOutboxMessage() = OutboxMessage(
        uuid = getObject("uuid", UUID::class.java),
        messageType = getString("message_type"),
        dedupKey = getString("dedup_key"),
        externalRef = getString("external_ref"),
        availableAt = getObject("available_at", OffsetDateTime::class.java).toInstant(),
        createdAt = getObject("created_at", OffsetDateTime::class.java).toInstant(),
        failureCount = getInt("failure_count"),
        claimToken = getObject("claim_token", UUID::class.java),
        leaseUntil = getObject("lease_until", OffsetDateTime::class.java).toInstant(),
    )

    private fun Instant.atUtc(): OffsetDateTime = atOffset(ZoneOffset.UTC)
}
