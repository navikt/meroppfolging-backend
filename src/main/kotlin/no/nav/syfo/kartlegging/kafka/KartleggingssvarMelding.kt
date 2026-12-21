package no.nav.syfo.kartlegging.kafka

import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

/** The message on team-esyfo.kartleggingssporsmal-svar-v2. See docs/kartleggingssvar-v2-meldingsmodell.md. */
data class KartleggingssvarMelding(
    val svarId: UUID,
    val kandidatId: UUID,
    val personident: String,
    val createdAt: Instant,
    val formSnapshot: JsonNode,
) {
    override fun toString() = "KartleggingssvarMelding(svarId=$svarId)"
}
