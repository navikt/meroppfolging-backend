import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.ktlint)
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
}

group = "no.nav.syfo"
version = "0.0.1-SNAPSHOT"
java.sourceCompatibility = JavaVersion.VERSION_25

repositories {
    mavenCentral()
    maven {
        url = uri("https://github-package-registry-mirror.gc.nav.no/cached/maven-release")
    }
}

dependencies {
    implementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))

    constraints {
        implementation(libs.lz4.java) {
            because("GHSA-mcr4-qmvw-px4g, GHSA-gm45-99xc-r7wv, GHSA-343h-94h5-c4wr, GHSA-48mj-8f7c-7qfm")
        }
        implementation(libs.snappy.java) {
            because("GHSA-gwq9-9ffj-mvrv, GHSA-q233-g92q-qxp6, GHSA-xqrx-qh46-34m7")
        }

        lockConstraintToVersion(dependencyVersion = springBootVersion(), lockToVersion = "4.2.0") {
            implementation(libs.tomcat.embed.core) {
                because("CVE in lower versions")
            }
            implementation(libs.tomcat.embed.el) {
                because("CVE in lower versions")
            }
            implementation(libs.tomcat.embed.websocket) {
                because("CVE in lower versions")
            }
        }
    }

    implementation("org.springframework.boot:spring-boot-starter")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-data-jdbc")
    implementation(libs.exposed.spring.boot4.starter)
    implementation(libs.exposed.java.time)
    implementation(libs.exposed.json)

    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.postgresql:postgresql")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.springframework.kafka:spring-kafka")
    implementation(libs.token.client.spring)
    implementation(libs.token.validation.spring)
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation(libs.logstash.logback.encoder)
    implementation(libs.esyfo.logger)
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-kafka-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.springframework.kafka:spring-kafka-test")
    testImplementation(libs.mockk)
    testImplementation(libs.kotest.runner.junit5)
    testImplementation(libs.kotest.runner.junit5.jvm)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotest.property)
    testImplementation(libs.kotest.extensions.testcontainers)
    testImplementation(libs.kotest.extensions.spring)
    testImplementation(libs.kotest.extensions.wiremock)
    testImplementation(libs.wiremock.standalone)
    testImplementation(libs.token.validation.spring.test)
    testImplementation(libs.testcontainers)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.kafka)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.springmockk)
}
tasks {
    named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
        this.archiveFileName.set("app.jar")
    }
    named<Jar>("jar") {
        enabled = false
    }
    named("check") {
        dependsOn("ktlintCheck")
    }
    withType<KotlinCompile> {
        compilerOptions {
            freeCompilerArgs.add("-Xjsr305=strict")
            jvmTarget.set(JvmTarget.JVM_25)
        }
    }
    withType<Test> {
        useJUnitPlatform()
    }
}

fun DependencyConstraintHandlerScope.lockConstraintToVersion(
    dependencyVersion: String,
    lockToVersion: String,
    block: DependencyConstraintHandlerScope.() -> Unit
) {
    if (dependencyVersion == lockToVersion) {
        block()
    } else {
        throw GradleException(
            "Dependency locked to: $lockToVersion. " +
                "Current version: $dependencyVersion. " +
                "Remove override or bump locked version.",
        )
    }
}

fun springBootVersion(): String = org.springframework.boot.gradle.plugin.SpringBootPlugin::class.java
    .`package`.implementationVersion
