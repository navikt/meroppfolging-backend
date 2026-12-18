package no.nav.syfo.outbox

/**
 * Delivers one outbox message type. Runs after the claim has committed and without an open
 * transaction. Throw to schedule a retry; external calls must be bounded by a timeout shorter than
 * the lease.
 */
interface OutboxMessageHandler {
    val messageType: String

    fun handle(message: OutboxMessage): OutboxResult
}

sealed interface OutboxResult {
    data object Sent : OutboxResult

    data class Cancelled(val reason: OutboxCancellationReason) : OutboxResult
}
