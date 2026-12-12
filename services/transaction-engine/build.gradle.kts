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
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml")
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(testFixtures(project(":libs:service-kit-data")))
    testImplementation(testFixtures(project(":libs:crypto-kit")))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

springBoot { mainClass.set("example.facepal.transactionengine.ApplicationKt") }

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") { archiveFileName.set("app.jar") }
tasks.named<Jar>("jar") { enabled = false }

tasks.test {
    systemProperty("facepal.root", rootDir.absolutePath)
    systemProperty("transaction-engine.fee-plans-file", rootDir.resolve("platform/billing/fee-plans.yaml").absolutePath)
    useJUnitPlatform { excludeTags("scale") }
}

// V.6: the engine's side of a big reconciliation day (ReconciliationScaleTest); not in `test`.
tasks.register<Test>("scaleTest") {
    description = "Exports and finalises a big day of reconciled payments"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("scale") }
    systemProperty("facepal.root", rootDir.absolutePath)
    systemProperty("transaction-engine.fee-plans-file", rootDir.resolve("platform/billing/fee-plans.yaml").absolutePath)
    systemProperty("engine.scale.payments", (findProperty("engine.scale.payments") ?: "50000").toString())
    systemProperty("engine.scale.parallel", (findProperty("engine.scale.parallel") ?: "1").toString())
    maxHeapSize = "1g"
    testLogging { showStandardStreams = true }
    outputs.upToDateWhen { false }
}
