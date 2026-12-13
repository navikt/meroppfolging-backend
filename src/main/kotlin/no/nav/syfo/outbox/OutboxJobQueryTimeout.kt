package no.nav.syfo.outbox

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Duration

/**
 * Deadline for each statement the outbox job runs. A statement waiting for a lock must release its
 * scheduler thread promptly. The wait for a connection from the pool comes on top.
 * Hikari's connectionTimeout bounds it (30 s by default).
 */
val OUTBOX_JOB_QUERY_TIMEOUT: Duration = Duration.ofSeconds(10)

/** Returns a template for the same database whose statements give up after [timeout]. */
fun NamedParameterJdbcTemplate.withQueryTimeout(timeout: Duration): NamedParameterJdbcTemplate {
    require(timeout >= Duration.ofSeconds(1)) {
        "JDBC counts query timeouts in whole seconds, so use at least 1 second"
    }
    val source = jdbcTemplate
    return NamedParameterJdbcTemplate(
        JdbcTemplate(checkNotNull(source.dataSource) { "The JdbcTemplate has no DataSource" }).apply {
            exceptionTranslator = source.exceptionTranslator
            queryTimeout = Math.toIntExact(timeout.seconds)
        },
    )
}
