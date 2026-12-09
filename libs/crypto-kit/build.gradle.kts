plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
    `java-test-fixtures`
}

// Signing keys for FacePal's own JWS (payment links, bank instructions), reached only through
// PKCS#11: SoftHSM locally, the HSM in the sites (ADR-0007, ADR-0014); field encryption through
// Vault Transit (ADR-0015). Red zone.
dependencies {
    api(libs.nimbus.jose)
    implementation(libs.bcpkix)

    testFixturesImplementation(platform("org.junit:junit-bom:5.11.4"))
    testFixturesImplementation("org.junit.jupiter:junit-jupiter-api")

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

apply(from = rootProject.file("gradle/softhsm-test.gradle.kts"))
