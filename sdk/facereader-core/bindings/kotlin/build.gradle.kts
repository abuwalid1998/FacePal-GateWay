plugins {
    alias(libs.plugins.kotlin.jvm)
    `java-library`
}

// The Kotlin binding of the FaceReader core (stage R, ADR-0022): NativeFaceReader, the sealed
// template vault and model package checks. Plain JVM, so the JNI bridge is tested on the build
// machine against the same C++ core the phone runs. Red zone: ML lead and security lead.
dependencies {
    api(project(":facereader-api"))
    implementation(libs.serialization.json)

    testImplementation(platform(libs.junit.bom))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// The host build of the core with its JNI library, for the tests. The phone build comes from
// the NDK (see sdk/facereader-core/README.md).
val coreDir = file("../../core")
val nativeDir = layout.buildDirectory.dir("native")
val buildNative by tasks.registering(Exec::class) {
    inputs.dir(coreDir.resolve("src"))
    inputs.dir(coreDir.resolve("include"))
    inputs.file(coreDir.resolve("CMakeLists.txt"))
    inputs.file(file("src/main/cpp/facereader_jni.cpp"))
    outputs.dir(nativeDir)
    val out = nativeDir.get().asFile.absolutePath
    commandLine(
        "sh",
        "-c",
        "cmake -S '${coreDir.absolutePath}' -B '$out' -DFR_JNI=ON -DFR_TESTS=OFF -DCMAKE_BUILD_TYPE=RelWithDebInfo > /dev/null && cmake --build '$out'",
    )
}

tasks.test {
    dependsOn(buildNative)
    systemProperty("java.library.path", nativeDir.get().asFile.absolutePath)
    systemProperty("facereader.packager", rootProject.file("../../ml/packaging/fr_package.py").absolutePath)
}
