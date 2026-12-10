plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// A sample bank app (P.7): enrols and pays in sandbox with the mock FaceReader. Point it at a
// stack with -Pfacepal.api=https://... -Psample.bankBackend=https://... (see sdk/android/README.md).
fun prop(name: String, default: String) = (findProperty(name) as String?) ?: default

android {
    namespace = "example.facepal.samplebank"
    compileSdk = 35

    defaultConfig {
        applicationId = "example.facepal.samplebank"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = project.version.toString()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        val linkHost = prop("facepal.linkHost", "pay.sandbox.facepal.example")
        manifestPlaceholders["facepalLinkHost"] = linkHost
        buildConfigField("String", "FACEPAL_API", "\"${prop("facepal.api", "")}\"")
        buildConfigField("String", "FACEPAL_LINK_HOST", "\"$linkHost\"")
        buildConfigField("String", "FACEPAL_TENANT", "\"${prop("facepal.tenant", "sbka")}\"")
        buildConfigField("String", "BANK_BACKEND", "\"${prop("sample.bankBackend", "https://bank.sandbox.facepal.example")}\"")
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":facepal"))
    implementation(project(":facereader-mock"))

    androidTestImplementation(testFixtures(project(":core")))
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.okhttp.tls)
}
