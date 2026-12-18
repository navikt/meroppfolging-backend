package no.nav.syfo.outbox

import java.time.Instant
import java.util.UUID

/**
 * A command to publish one immutable domain event. [dedupKey] and [externalRef] must be opaque
 * identifiers, never personal identifiers or answers.
 */
data class NewOutboxMessage(
    val messageType: String,
    val dedupKey: String,
    val externalRef: String,
    val availableAt: Instant,
    val uuid: UUID = UUID.randomUUID(),
) {
    init {
        require(messageType.isNotBlank()) { "messageType must not be blank" }
        require(dedupKey.isNotBlank()) { "dedupKey must not be blank" }
        require(externalRef.isNotBlank()) { "externalRef must not be blank" }
    }
}

/** A message claimed by this worker. Every later transition must present [claimToken]. */
data class OutboxMessage(
    val uuid: UUID,
    val messageType: String,
    val dedupKey: String,
    val externalRef: String,
    val availableAt: Instant,
    val createdAt: Instant,
    val failureCount: Int,
    val claimToken: UUID,
    val leaseUntil: Instant,
)

enum class OutboxCancellationReason {
    SOURCE_NOT_FOUND,
}

/** Waiting messages are not sent or cancelled yet, including messages in backoff and claimed messages. */
data class OutboxQueueSnapshot(
    val waitingCount: Long,
    val oldestWaitingCreatedAt: Instant?,
    val retryingCount: Long,
    val expiredClaimCount: Long,
)
