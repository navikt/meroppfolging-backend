package no.nav.syfo

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

/**
 * Runs [block] while another connection holds an exclusive lock on [table]. The lock is released when [block]
 * ends, or after 5 seconds at the latest, so a statement without a deadline waits and then succeeds.
 */
fun <T> whileTableIsLocked(
    transactionTemplate: TransactionTemplate,
    jdbcTemplate: JdbcTemplate,
    table: String,
    block: () -> T,
): T {
    val locked = CountDownLatch(1)
    val release = CountDownLatch(1)
    val executor = Executors.newSingleThreadExecutor()
    try {
        executor.submit {
            transactionTemplate.execute {
                jdbcTemplate.execute("LOCK TABLE $table IN ACCESS EXCLUSIVE MODE")
                locked.countDown()
                release.await(5, SECONDS)
            }
        }
        check(locked.await(10, SECONDS)) { "Could not lock $table" }
        return block()
    } finally {
        release.countDown()
        executor.shutdown()
        executor.awaitTermination(30, SECONDS)
    }
}
