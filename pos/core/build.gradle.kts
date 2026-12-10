plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

// The till's rules (ADR-0021), plain JVM so every rule is tested without a terminal: the sale and
// its result, the NFC Type 4 tag, the QR encoder, the slip, refunds and the merchant API client.
// The terminal vendor's SDK sits behind the Terminal interface; the Android app supplies it.
dependencies {
    api(libs.okhttp)
    implementation(libs.serialization.json)
    implementation(libs.zxing.core)

    testImplementation(platform(libs.junit.bom))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation(libs.okhttp.mockwebserver)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    systemProperty("facepal.contracts", rootProject.file("../contracts").absolutePath)
}
