package example.facepal.facereader.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

class ModelPackageTest {
    @TempDir
    lateinit var dir: File

    /** Generated at test time, never committed (CLAUDE.md). */
    private fun keys(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private val steps = mapOf("detection" to "det.tflite", "embedding" to "emb.tflite", "pad" to "pad.tflite", "deepfake" to "df.tflite")

    private fun sha256(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    private fun signed(key: KeyPair): File {
        steps.values.forEach { File(dir, it).writeBytes(it.toByteArray()) }
        val files =
            steps.entries.joinToString(",") { (step, name) ->
                val f = File(dir, name)
                """{"step":"$step","name":"$name","bytes":${f.length()},"sha256":"${sha256(f)}","card":"ml/models/cards/x.md"}"""
            }
        val manifest =
            """{"format":"facereader-package/1","version":"fr-1.0.0","created":"2026-12-10T00:00:00Z",""" +
                """"embedding_size":512,"match_scale":14.0,"match_offset":0.55,"files":[$files]}"""
        File(dir, "manifest.json").writeText(manifest)
        val sig = Signature.getInstance("SHA256withECDSA").apply { initSign(key.private) }
        sig.update(manifest.toByteArray())
        File(dir, "manifest.sig").writeBytes(sig.sign())
        return dir
    }

    @Test
    fun `a package signed by a pinned key opens`() {
        val key = keys()
        val pkg = ModelPackage.open(signed(key), listOf(keys().public, key.public))
        assertEquals("fr-1.0.0", pkg.version)
        assertEquals(512, pkg.embeddingSize)
        assertEquals(steps.keys, pkg.files.keys)
    }

    @Test
    fun `any change is refused`() {
        val key = keys()
        signed(key)
        assertThrows<ModelPackage.Invalid> { ModelPackage.open(dir, listOf(keys().public)) }

        File(dir, "emb.tflite").writeText("emb.tfliteX") // same step, different bytes
        assertThrows<ModelPackage.Invalid> { ModelPackage.open(dir, listOf(key.public)) }

        signed(key)
        File(dir, "extra.so").writeText("x")
        assertThrows<ModelPackage.Invalid> { ModelPackage.open(dir, listOf(key.public)) }
    }

    @Test
    fun `a package from the release tool opens here`() {
        // The Python tool (ml/packaging) and this verifier must agree; skipped where Python's
        // cryptography package is not installed.
        val tool = File(System.getProperty("facereader.packager"))
        val python = ProcessBuilder("python3", "-c", "import cryptography").start().waitFor() == 0
        assumeTrue(tool.isFile && python)
        val key = keys()
        val pem =
            "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(key.private.encoded) + "\n-----END PRIVATE KEY-----\n"
        val keyFile = File(dir.parentFile, "release-${System.nanoTime()}.pem").apply { writeText(pem) }
        try {
            steps.values.forEach { File(dir, it).writeBytes(it.toByteArray()) }
            val args = mutableListOf("python3", tool.path, "sign", "--dir", dir.path, "--version", "fr-2.0.0", "--embedding-size", "256")
            args += listOf("--match-scale", "12.5", "--match-offset", "0.5", "--key", keyFile.path, "--no-card-check")
            steps.forEach { (s, n) -> args += listOf("--file", "$s=$n=ml/models/cards/x.md") }
            assertEquals(0, ProcessBuilder(args).inheritIO().start().waitFor())
        } finally {
            keyFile.delete()
        }
        val public = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(key.public.encoded))
        val pkg = ModelPackage.open(dir, listOf(public))
        assertEquals("fr-2.0.0", pkg.version)
        assertEquals(12.5f, pkg.matchScale)
    }
}
