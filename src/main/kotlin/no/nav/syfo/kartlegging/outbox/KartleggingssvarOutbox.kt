package no.nav.syfo.kartlegging.outbox

import no.nav.syfo.kartlegging.domain.PersistedKartleggingssporsmal
import no.nav.syfo.outbox.NewOutboxMessage

const val KARTLEGGINGSSVAR_MESSAGE_TYPE = "PUBLISER_KARTLEGGINGSSVAR"

// The backfill must use the same message type, dedup key and external reference, so that an answer
// never gets more than one outbox row.
fun PersistedKartleggingssporsmal.toKartleggingssvarOutboxMessage() = NewOutboxMessage(
    messageType = KARTLEGGINGSSVAR_MESSAGE_TYPE,
    dedupKey = uuid.toString(),
    externalRef = uuid.toString(),
    availableAt = createdAt,
)
