plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
}

// The trust engine (docs/design/solution-design.md 4.8, ADR-0014). Stateless apart from the
// Redis replay store; the whole service is reviewed by the security lead.
dependencies {
    implementation(project(":libs:service-kit"))
    implementation(project(":libs:crypto-kit"))
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml")
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(testFixtures(project(":libs:crypto-kit")))
    testImplementation(libs.jqwik)
    testImplementation(libs.jazzer.junit)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

springBoot { mainClass.set("example.facepal.trustengine.ApplicationKt") }

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") { archiveFileName.set("app.jar") }
tasks.named<Jar>("jar") { enabled = false }

tasks.test {
    systemProperty("facepal.root", rootDir.absolutePath)
    // Jazzer runs the fuzz tests on their saved inputs in every build; JAZZER_FUZZ=1 fuzzes.
    environment("JAZZER_FUZZ", System.getenv("JAZZER_FUZZ") ?: "")
    // Instrument FacePal's parsers and the JOSE library, not only the test's own package.
    systemProperty("jazzer.instrumentation_includes", "example.facepal.**:com.nimbusds.**")
}
