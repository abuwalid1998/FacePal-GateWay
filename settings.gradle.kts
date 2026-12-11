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
include(":libs:crypto-kit")
project(":libs:crypto-kit").projectDir = file("libs/crypto-kit")

include(":libs:kotlin-common")
project(":libs:kotlin-common").projectDir = file("libs/kotlin-common")

include(":templates:kotlin-service")
project(":templates:kotlin-service").projectDir = file("templates/kotlin-service")

include(":services:payment-request")
project(":services:payment-request").projectDir = file("services/payment-request")

include(":services:trust-engine")
project(":services:trust-engine").projectDir = file("services/trust-engine")

include(":services:fpid-vault")
project(":services:fpid-vault").projectDir = file("services/fpid-vault")

include(":services:transaction-engine")
project(":services:transaction-engine").projectDir = file("services/transaction-engine")

include(":services:merchant-api")
project(":services:merchant-api").projectDir = file("services/merchant-api")

include(":services:risk-engine")
project(":services:risk-engine").projectDir = file("services/risk-engine")

include(":services:dashboard-bff")
project(":services:dashboard-bff").projectDir = file("services/dashboard-bff")

include(":services:reconciliation")
project(":services:reconciliation").projectDir = file("services/reconciliation")
