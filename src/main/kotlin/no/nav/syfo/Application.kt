package no.nav.syfo

import no.nav.security.token.support.spring.api.EnableJwtTokenValidation
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
import org.springframework.boot.runApplication

@SpringBootApplication(exclude = [DataSourceTransactionManagerAutoConfiguration::class])
@EnableJwtTokenValidation
class Application

fun main(args: Array<String>) {
    runApplication<Application>(args = args)
}
