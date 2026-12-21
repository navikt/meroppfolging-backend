package no.nav.syfo

import org.springframework.boot.fromApplication
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.testcontainers.service.connection.ServiceConnection
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.support.NoOpTaskScheduler
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.kafka.KafkaContainer
import org.testcontainers.utility.DockerImageName

@TestConfiguration(proxyBeanMethods = false)
class LocalApplication {

    // Tests run jobs explicitly so the scheduler cannot claim rows in the middle of a test.
    @Bean
    @Profile("test")
    fun taskScheduler() = NoOpTaskScheduler()

    @Bean
    @ServiceConnection
    fun kafkaContainer(): KafkaContainer = KafkaContainer(DockerImageName.parse("apache/kafka"))

    @Bean
    @ServiceConnection
    fun dbContainer(): PostgreSQLContainer<Nothing> =
        PostgreSQLContainer<Nothing>(DockerImageName.parse("postgres:17-alpine")).apply {
            withDatabaseName("testdb")
            withUsername("test")
            withPassword("test")
        }
}

fun main(args: Array<String>) {
    fromApplication<Application>().with(LocalApplication::class.java).run(*args)
}
