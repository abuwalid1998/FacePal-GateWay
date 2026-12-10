plugins {
    alias(libs.plugins.kotlin.jvm)
}

// Scripted stand-in until stage R; never used by a production build of a bank app.
dependencies {
    api(project(":facereader-api"))
    testImplementation(platform(libs.junit.bom))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
