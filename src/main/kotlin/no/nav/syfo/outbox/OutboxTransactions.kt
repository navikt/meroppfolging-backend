package no.nav.syfo.outbox

import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.jdbc.support.SQLExceptionSubclassTranslator
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionOperations
import java.sql.SQLException
import java.time.Duration

/** Per-statement deadline for the job. Waiting for a connection from the pool comes on top. */
val OUTBOX_JOB_QUERY_TIMEOUT: Duration = Duration.ofSeconds(10)

@Component
class OutboxTransactions(
    private val transactions: TransactionOperations,
    jobQueryTimeout: Duration = OUTBOX_JOB_QUERY_TIMEOUT,
) {
    init {
        require(jobQueryTimeout >= Duration.ofSeconds(1)) { "JDBC counts query timeouts in whole seconds" }
    }

    private val jobTimeoutSeconds = Math.toIntExact(jobQueryTimeout.seconds)
    private val exceptionTranslator = SQLExceptionSubclassTranslator()

    fun <T : Any> execute(query: JdbcTransaction.() -> T): T = checkNotNull(
        transactions.execute {
            try {
                TransactionManager.current().query()
            } catch (e: ExposedSQLException) {
                // Preserve Spring's DataAccessException contract, including QueryTimeoutException.
                val cause = e.cause as? SQLException ?: e
                throw exceptionTranslator.translate("Outbox query", null, cause)
                    ?: UncategorizedSQLException("Outbox query", null, cause)
            }
        },
    )

    fun <T : Any> jobQuery(query: JdbcTransaction.() -> T): T = execute {
        // A job query can join an existing transaction. Never extend or leak its deadline.
        val previousTimeout = queryTimeout
        queryTimeout = previousTimeout?.takeIf { it in 1..jobTimeoutSeconds } ?: jobTimeoutSeconds
        try {
            query()
        } finally {
            queryTimeout = previousTimeout
        }
    }
}
