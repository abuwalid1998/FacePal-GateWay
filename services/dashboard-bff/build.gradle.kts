plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
}

dependencies {
    implementation(project(":libs:service-kit"))
    implementation(project(":libs:service-kit-data"))
    implementation(project(":libs:crypto-kit"))
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    // PDF reports, with Arabic letters joined and ordered (ADR-0072).
    implementation(libs.pdfbox)
    implementation(libs.icu4j)
    // Scheduled reports to the bank's SFTP server (ADR-0074); the tests run the server side.
    implementation(libs.sshd.sftp)

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(testFixtures(project(":libs:service-kit-data")))
    testImplementation(testFixtures(project(":libs:crypto-kit")))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

springBoot { mainClass.set("example.facepal.dashboardbff.ApplicationKt") }

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") { archiveFileName.set("app.jar") }
tasks.named<Jar>("jar") { enabled = false }

// The policy tests start a real OPA from OPA_BIN or PATH (skipped when missing, unless
// FACEPAL_REQUIRE_OPA=1), loading ../policy, the sidecar's bundle.
tasks.named<Test>("test") {
    systemProperty("dashboard.policyDir", file("policy").absolutePath)
    systemProperty("dashboard.contractsDir", rootProject.file("contracts").absolutePath)
}
