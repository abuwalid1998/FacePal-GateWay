plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

// The library a bank adds to its app (stage P): FacePal.init, FacePal.enrol, FacePal.approve.
// Keys in StrongBox or the TEE, attested; Play Integrity; App Links; screens in Arabic and English.
android {
    namespace = "example.facepal.sdk"
    compileSdk = 35

    defaultConfig {
        // StrongBox, setUnlockedDeviceRequired and key attestation with app IDs need Android 9.
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")
        buildConfigField("String", "SDK_VERSION", "\"${project.version}\"")
        // The bank's app sets the link host of its FacePal environment; this default is the sandbox.
        manifestPlaceholders["facepalLinkHost"] = "pay.sandbox.facepal.example"
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    lint {
        abortOnError = true
        warningsAsErrors = false
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api(project(":core"))
    api(project(":facereader-native")) // NativeFaceReader and the template vault; the core .so is packaged with the NDK (stage R open item)
    implementation(libs.play.integrity)

    testImplementation(testFixtures(project(":core")))
    testImplementation(project(":facereader-mock"))
    testImplementation(libs.okhttp.tls)
    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.okhttp.mockwebserver)
}
