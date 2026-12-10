plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
    `java-test-fixtures`
}

// The SDK's platform-neutral rules (ADR-0020): link checks, the challenge, approval and device
// proof signing, signed settings, the setup flow and the pinned API client. Plain JVM so every
// rule is tested without a phone; the Android library supplies keys, attestation and screens.
dependencies {
    api(project(":facereader-api"))
    api(libs.okhttp)
    implementation(libs.serialization.json)

    testFixturesApi(libs.okhttp)

    testImplementation(project(":facereader-mock"))
    testImplementation(platform(libs.junit.bom))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.okhttp.tls)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    // Shared test vectors with the servers live in contracts/.
    systemProperty("facepal.contracts", rootProject.file("../../contracts").absolutePath)
    systemProperty("facepal.strings", rootProject.file("../strings/facepal-strings.json").absolutePath)
}
