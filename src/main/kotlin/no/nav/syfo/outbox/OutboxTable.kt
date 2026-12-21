package no.nav.syfo.outbox

import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.java.javaUUID
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone

internal enum class OutboxStatus { READY, CLAIMED, SENT, CANCELLED }

// Flyway owns the schema. Only columns used by the DSL are mapped here.
internal object OutboxTable : Table("outbox") {
    val uuid = javaUUID("uuid")
    val messageType = text("message_type")
    val createdAt = timestampWithTimeZone("created_at")
    val status = text("status").transform(OutboxStatus::valueOf, OutboxStatus::name)
    val claimToken = javaUUID("claim_token").nullable()
    val leaseUntil = timestampWithTimeZone("lease_until").nullable()
    val completedAt = timestampWithTimeZone("completed_at").nullable()
    val cancellationReason = text("cancellation_reason")
        .transform(OutboxCancellationReason::valueOf, OutboxCancellationReason::name).nullable()
    val failureCount = integer("failure_count")
    val lastFailureAt = timestampWithTimeZone("last_failure_at").nullable()
    val availableAt = timestampWithTimeZone("available_at")
}
