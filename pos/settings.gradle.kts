// The FacePal POS plug-in (stage Q, ADR-0021). Its own build, like sdk/android: the Android Gradle
// plugin and the Android SDK are needed here only, never by the services' build at the root.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "facepal-pos"

include(":core")          // the till's rules, plain JVM: sale, NFC tag, QR, slip, refund, merchant API
include(":test-terminal") // a terminal on the command line for sandbox runs (Q.4, make e2e)

// The Android app needs the Android SDK; leave it out with -Ppos.jvmOnly=true (CI's quick job, make e2e).
if (providers.gradleProperty("pos.jvmOnly").orNull != "true") {
    include(":app")
}
