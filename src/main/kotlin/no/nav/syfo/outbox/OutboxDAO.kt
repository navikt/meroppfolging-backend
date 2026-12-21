package no.nav.syfo.outbox

import org.jetbrains.exposed.v1.core.Case
import org.jetbrains.exposed.v1.core.Count
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.java.UUIDColumnType
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.min
import org.jetbrains.exposed.v1.core.plus
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.UpdateStatement
import org.jetbrains.exposed.v1.javatime.JavaOffsetDateTimeColumnType
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.update
import org.springframework.stereotype.Repository
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@Repository
class OutboxDAO(private val transactions: OutboxTransactions) {

    /**
     * Uses the caller's transaction, so the row is committed or rolled back together with the
     * domain change. It runs on the caller's thread, so the job's deadline does not apply.
     * Returns false when the message type and dedup key already exist.
     */
    fun enqueue(message: NewOutboxMessage): Boolean = transactions.execute {
        // insertIgnore would also swallow a collision on the primary key.
        execReturning(
            """
            INSERT INTO outbox (uuid, message_type, dedup_key, external_ref, payload, available_at)
            VALUES (?, ?, ?, ?, '{}'::jsonb, ?)
            ON CONFLICT (message_type, dedup_key) DO NOTHING
            RETURNING uuid
            """.trimIndent(),
            UUIDColumnType() to message.uuid,
            TextColumnType() to message.messageType,
            TextColumnType() to message.dedupKey,
            TextColumnType() to message.externalRef,
            JavaOffsetDateTimeColumnType() to message.availableAt.atUtc(),
        ) { it.next() }
    }

    /**
     * Claims due rows and rows with an expired lease in one statement. SKIP LOCKED lets replicas
     * claim disjoint rows without waiting for each other.
     */
    fun claim(messageType: String, now: Instant, limit: Int, leaseDuration: Duration): List<OutboxMessage> {
        require(limit > 0) { "limit must be greater than zero" }
        require(leaseDuration > Duration.ZERO) { "leaseDuration must be positive" }

        val claimed: List<OutboxMessage> = transactions.jobQuery {
            execReturning(
                """
                WITH candidates AS MATERIALIZED (
                    SELECT uuid
                    FROM outbox
                    WHERE message_type = ?
                      AND (
                          (status = 'READY' AND available_at <= ?)
                          OR (status = 'CLAIMED' AND lease_until <= ?)
                      )
                    ORDER BY available_at, created_at, uuid
                    LIMIT ?
                    FOR UPDATE SKIP LOCKED
                )
                UPDATE outbox
                SET status = 'CLAIMED',
                    claim_token = ?,
                    lease_until = ?
                FROM candidates
                WHERE outbox.uuid = candidates.uuid
                RETURNING outbox.uuid, outbox.message_type, outbox.dedup_key, outbox.external_ref,
                    outbox.available_at, outbox.created_at, outbox.failure_count, outbox.claim_token,
                    outbox.lease_until
                """.trimIndent(),
                TextColumnType() to messageType,
                JavaOffsetDateTimeColumnType() to now.atUtc(),
                JavaOffsetDateTimeColumnType() to now.atUtc(),
                IntegerColumnType() to limit,
                UUIDColumnType() to UUID.randomUUID(),
                JavaOffsetDateTimeColumnType() to now.plus(leaseDuration).atUtc(),
            ) { rows ->
                buildList {
                    while (rows.next()) add(rows.toOutboxMessage())
                }
            }
        }
        return claimed.sortedWith(compareBy({ it.availableAt }, { it.createdAt }, { it.uuid.toString() }))
    }

    fun markSent(uuid: UUID, claimToken: UUID, completedAt: Instant): Boolean = updateClaim(uuid, claimToken) {
        it[status] = OutboxStatus.SENT
        it[OutboxTable.completedAt] = completedAt.atUtc()
    }

    fun markCancelled(uuid: UUID, claimToken: UUID, reason: OutboxCancellationReason, completedAt: Instant): Boolean =
        updateClaim(uuid, claimToken) {
            it[status] = OutboxStatus.CANCELLED
            it[cancellationReason] = reason
            it[OutboxTable.completedAt] = completedAt.atUtc()
        }

    fun recordFailure(uuid: UUID, claimToken: UUID, failedAt: Instant, retryAt: Instant): Boolean =
        updateClaim(uuid, claimToken) {
            it[status] = OutboxStatus.READY
            it[failureCount] = failureCount + 1
            it[lastFailureAt] = failedAt.atUtc()
            it[availableAt] = retryAt.atUtc()
        }

    private fun updateClaim(uuid: UUID, claimToken: UUID, update: OutboxTable.(UpdateStatement) -> Unit): Boolean =
        transactions.jobQuery {
            OutboxTable.update({
                (OutboxTable.uuid eq uuid) and
                    (OutboxTable.status eq OutboxStatus.CLAIMED) and
                    (OutboxTable.claimToken eq claimToken)
            }) {
                it[OutboxTable.claimToken] = null
                it[leaseUntil] = null
                update(it)
            } == 1
        }

    fun queueSnapshot(messageType: String, now: Instant): OutboxQueueSnapshot = transactions.jobQuery {
        val waiting = OutboxTable.uuid.count()
        val oldest = OutboxTable.createdAt.min()
        val retrying = countWhen(OutboxTable.failureCount greater 0)
        val expired = countWhen(
            (OutboxTable.status eq OutboxStatus.CLAIMED) and (OutboxTable.leaseUntil lessEq now.atUtc()),
        )
        val row = OutboxTable.select(waiting, oldest, retrying, expired).where {
            (OutboxTable.messageType eq messageType) and
                (OutboxTable.status inList listOf(OutboxStatus.READY, OutboxStatus.CLAIMED))
        }.single()
        OutboxQueueSnapshot(
            waitingCount = row[waiting],
            oldestWaitingCreatedAt = row[oldest]?.toInstant(),
            retryingCount = row[retrying],
            expiredClaimCount = row[expired],
        )
    }

    private fun countWhen(condition: Op<Boolean>) = Count(Case().When(condition, intLiteral(1)))

    // PostgreSQL RETURNING produces a result set even when the statement starts with INSERT or WITH.
    private fun <T : Any> JdbcTransaction.execReturning(
        sql: String,
        vararg args: Pair<IColumnType<*>, Any>,
        read: (ResultSet) -> T,
    ): T = checkNotNull(exec(sql, args.asList(), StatementType.SELECT, read))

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
