plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.dependency.management)
    `java-library`
    `java-test-fixtures`
}

dependencyManagement {
    imports { mavenBom("org.springframework.boot:spring-boot-dependencies:${libs.versions.spring.boot.get()}") }
}

// Persistence for Kotlin services: Spring JDBC (JdbcClient), Flyway, the PostgreSQL driver
// (YugabyteDB speaks the PostgreSQL protocol) and the transactional outbox (ADR-0013).
dependencies {
    api(project(":libs:service-kit"))
    api("org.springframework.boot:spring-boot-starter-jdbc")
    api("org.flywaydb:flyway-core")
    api("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    testFixturesApi("org.junit.jupiter:junit-jupiter-api")
    testFixturesApi("org.springframework:spring-test")
    testFixturesImplementation("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.postgresql:postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
