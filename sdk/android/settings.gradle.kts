// The FacePal Android SDK (stage P, ADR-0020). Its own build: the Android Gradle plugin and the
// Android SDK are needed here only, never by the services' build at the repository root.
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

rootProject.name = "facepal-android"

// The FaceReader interface and its stand-in live with the reader (red zone, sdk/facereader-core).
include(":facereader-api")
project(":facereader-api").projectDir = file("../facereader-core/api/kotlin")
include(":facereader-mock")
project(":facereader-mock").projectDir = file("../facereader-core/mock/kotlin")
include(":facereader-native")
project(":facereader-native").projectDir = file("../facereader-core/bindings/kotlin")

include(":core")            // platform-neutral rules, plain JVM: links, challenge, signing, settings, API
include(":facepal")         // the Android library banks add: keys, attestation, links, screens
include(":sample-bank-app") // a bank app that enrols and pays in sandbox
