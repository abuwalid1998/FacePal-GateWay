plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.dependency.management)
    `java-library`
}

dependencyManagement {
    imports { mavenBom("org.springframework.boot:spring-boot-dependencies:${libs.versions.spring.boot.get()}") }
}

dependencies {
    api(project(":libs:kotlin-common"))
    api("org.springframework.boot:spring-boot-starter-web")
    api("org.springframework.boot:spring-boot-starter-actuator")
    api("org.springframework.boot:spring-boot-starter-validation")
    api("com.fasterxml.jackson.module:jackson-module-kotlin")
    api(libs.logstash.encoder)
    // Traces over OTLP to the collector, metrics for Prometheus (stage H).
    api("io.micrometer:micrometer-tracing-bridge-otel")
    api("io.opentelemetry:opentelemetry-exporter-otlp")
    api("io.micrometer:micrometer-registry-prometheus")
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation(libs.bcpkix)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// contracts/callers.yaml travels inside the library, so each service enforces the file it was
// built with (ADR-0052).
tasks.processResources {
    from(rootProject.file("contracts/callers.yaml")) { into("facepal") }
}
