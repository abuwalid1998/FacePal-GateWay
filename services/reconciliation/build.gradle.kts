plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
}

dependencies {
    implementation(project(":libs:service-kit"))
    implementation(project(":libs:service-kit-data"))
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml")
    // COPY for loading files and FacePal's records (ADR-0034).
    implementation("org.postgresql:postgresql")
    // RP-21 to RP-24 from the lakehouse (ADR-0039): Trino in production, DuckDB in the tests.
    runtimeOnly("io.trino:trino-jdbc:484")
    testRuntimeOnly("org.duckdb:duckdb_jdbc:2.0.1.0")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(testFixtures(project(":libs:service-kit-data")))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

springBoot { mainClass.set("example.facepal.reconciliation.ApplicationKt") }

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") { archiveFileName.set("app.jar") }
tasks.named<Jar>("jar") { enabled = false }

tasks.test {
    systemProperty("facepal.root", rootDir.absolutePath)
    useJUnitPlatform { excludeTags("scale") }
}

// V.6: a simulated day of a million payments (MillionPaymentDayTest); minutes, so not in `test`.
// -Precon.scale.payments=n changes the size. The heap is fixed so memory is part of the result.
tasks.register<Test>("scaleTest") {
    description = "Reconciles a simulated day of a million payments with seeded breaks"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("scale") }
    systemProperty("facepal.root", rootDir.absolutePath)
    systemProperty("recon.scale.payments", (findProperty("recon.scale.payments") ?: "1000000").toString())
    maxHeapSize = "1g"
    testLogging { showStandardStreams = true }
    outputs.upToDateWhen { false }
}
