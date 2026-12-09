import java.security.SecureRandom

// A SoftHSM token for a project's tests, created at test time with generated PINs (CLAUDE.md:
// test keys are never committed). Applied with `apply(from = rootProject.file(...))`. The test
// JVM gets SOFTHSM2_CONF and FACEPAL_TEST_SOFTHSM_DIR (files: library, slot, pin). Skipped when
// softhsm2-util is missing, unless FACEPAL_REQUIRE_SOFTHSM=1 (CI).
tasks.named("test", Test::class.java) {
    val dir = layout.buildDirectory.dir("softhsm").get().asFile
    environment("SOFTHSM2_CONF", File(dir, "softhsm2.conf").absolutePath)
    environment("FACEPAL_TEST_SOFTHSM_DIR", dir.absolutePath)
    doFirst {
        dir.deleteRecursively()
        File(dir, "tokens").mkdirs()
        val conf = File(dir, "softhsm2.conf")
        conf.writeText("directories.tokendir = ${File(dir, "tokens").absolutePath}\nobjectstore.backend = file\nlog.level = ERROR\n")
        val util = listOf("/usr/bin/softhsm2-util", "/usr/local/bin/softhsm2-util", "/opt/homebrew/bin/softhsm2-util").firstOrNull { File(it).canExecute() }
        if (util == null) {
            check(System.getenv("FACEPAL_REQUIRE_SOFTHSM") != "1") { "softhsm2-util not found and FACEPAL_REQUIRE_SOFTHSM=1" }
        } else {
            val random = SecureRandom()
            fun pin() = (1..16).map { "abcdefghijkmnpqrstuvwxyz23456789"[random.nextInt(32)] }.joinToString("")
            val pin = pin()
            val proc =
                ProcessBuilder(util, "--init-token", "--free", "--label", "facepal-test", "--pin", pin, "--so-pin", pin())
                    .redirectErrorStream(true)
                    .also { it.environment()["SOFTHSM2_CONF"] = conf.absolutePath }
                    .start()
            val out = proc.inputStream.bufferedReader().readText()
            check(proc.waitFor() == 0) { "softhsm2-util failed: $out" }
            val slot = Regex("reassigned to slot (\\d+)").find(out)?.groupValues?.get(1) ?: error("no slot in: $out")
            File(dir, "pin").writeText(pin)
            File(dir, "slot").writeText(slot)
            File(dir, "library").writeText(
                listOf("/usr/lib/softhsm/libsofthsm2.so", "/usr/lib/x86_64-linux-gnu/softhsm/libsofthsm2.so", "/opt/homebrew/lib/softhsm/libsofthsm2.so")
                    .first { File(it).exists() },
            )
        }
    }
}
