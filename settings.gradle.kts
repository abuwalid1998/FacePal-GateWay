rootProject.name = "facepal"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories { mavenCentral() }
}

include(":libs:service-kit")
project(":libs:service-kit").projectDir = file("libs/service-kit")

include(":libs:service-kit-data")
project(":libs:service-kit-data").projectDir = file("libs/service-kit-data")

// Every Kotlin project is listed here. `make new-service` appends to this list.
include(":libs:kotlin-common")
project(":libs:kotlin-common").projectDir = file("libs/kotlin-common")

include(":templates:kotlin-service")
project(":templates:kotlin-service").projectDir = file("templates/kotlin-service")
