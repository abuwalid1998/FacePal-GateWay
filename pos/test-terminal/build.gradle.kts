plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

// A terminal on the command line (Q.4): the POS core with the emulator terminal, for sandbox runs
// and make e2e. Prints one JSON line per event on stdout and the QR for people on stderr.
dependencies {
    implementation(project(":core"))
    implementation(libs.serialization.json)
}

application {
    mainClass.set("example.facepal.pos.testterminal.MainKt")
    applicationName = "facepal-test-terminal"
}
