plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
}

// The FPID vault: FPID records, device registry, consents (design 4.9, ADR-0015).
dependencies {
    implementation(project(":libs:service-kit"))
    implementation(project(":libs:service-kit-data"))
    implementation(project(":libs:crypto-kit"))
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml")
    // Platform attestation (ADR-0020): ASN.1 key descriptions, App Attest CBOR, Play Integrity JWE.
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-cbor")
    implementation(libs.bcpkix)
    implementation(libs.nimbus.jose)
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(testFixtures(project(":libs:service-kit-data")))
    testImplementation(testFixtures(project(":libs:crypto-kit")))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

springBoot { mainClass.set("example.facepal.fpidvault.ApplicationKt") }

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") { archiveFileName.set("app.jar") }
tasks.named<Jar>("jar") { enabled = false }

// Tests start a dev Vault from the vault binary on PATH (or VAULT_BIN); CI sets
// FACEPAL_REQUIRE_VAULT=1 so a missing binary fails instead of skipping.
tasks.test { systemProperty("facepal.root", rootDir.absolutePath) }
