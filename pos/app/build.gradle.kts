plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// The POS plug-in app (Q.1, Q.2): the till's FacePal key on an Android terminal. The vendor's SDK
// is bound through the Terminal interface (pos.vendorTerminal names its class); without one the
// app runs the emulator terminal, which presents the tag through host card emulation.
//   -Ppos.merchantApi=https://sandbox.merchant.api.facepal.example -Ppos.terminalId=term_001_01
fun prop(name: String, default: String) = (findProperty(name) as String?) ?: default

android {
    namespace = "example.facepal.pos.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "example.facepal.pos"
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = project.version.toString()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "MERCHANT_API", "\"${prop("pos.merchantApi", "https://sandbox.merchant.api.facepal.example")}\"")
        buildConfigField("String", "TERMINAL_ID", "\"${prop("pos.terminalId", "")}\"")
        buildConfigField("String", "LINK_HOSTS", "\"${prop("pos.linkHosts", "pay.sandbox.facepal.example")}\"")
        buildConfigField("String", "VENDOR_TERMINAL", "\"${prop("pos.vendorTerminal", "")}\"")
        buildConfigField("String", "SHOP_NAME", "\"${prop("pos.shopName", "")}\"")
        buildConfigField("String", "CURRENCY", "\"${prop("pos.currency", "ILS")}\"")
        buildConfigField("String", "COUNTRY_CODE", "\"${prop("pos.countryCode", "970")}\"")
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
    implementation(project(":core"))

    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.ext)
}
