package example.facepal.fpidvault

import example.facepal.fpidvault.enrolment.Enrolments
import example.facepal.fpidvault.enrolment.Validation
import example.facepal.fpidvault.tenants.FileTenantDirectory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class RulesTest {

    @Test
    fun `a bank's apps are read from its file and checked`() {
        val dir = kotlin.io.path.createTempDirectory("tenants").toFile()
        File(dir, "bnka.yaml").writeText(
            """
            id: bnka
            name: Bank A
            apps:
              android:
                package: ps.example.banka
                signing_cert_sha256: ["AB:CD:${"00:".repeat(28)}EF:01"]
              ios:
                app_id: ABCDE12345.ps.example.banka
            """.trimIndent(),
        )
        val t = FileTenantDirectory(dir.path).find("bnka")!!
        assertEquals("ps.example.banka", t.android!!.packageName)
        assertEquals(setOf("abcd" + "00".repeat(28) + "ef01"), t.android!!.signingCertSha256)
        assertEquals("ABCDE12345.ps.example.banka", t.ios!!.appId)
        assertFalse(t.ios!!.allowDevelopment)

        File(dir, "bnka.yaml").writeText("id: bnka\napps:\n  android:\n    package: x\n    signing_cert_sha256: [nothex]\n")
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> { FileTenantDirectory(dir.path) }
        dir.deleteRecursively()
    }

    @Test
    fun `card numbers are recognised`() {
        assertTrue(Validation.looksLikeCardNumber("4111111111111111"))
        assertTrue(Validation.looksLikeCardNumber("5500-0000-0000-0004"))
        assertFalse(Validation.looksLikeCardNumber("4111111111111112"))
        assertFalse(Validation.looksLikeCardNumber("acct_tok_4111111111111111"))
        assertFalse(Validation.looksLikeCardNumber("123456789012"))
    }

    @Test
    fun `FPIDs are random 128-bit numbers in the contract's form`() {
        val ids = (1..1000).map { Enrolments.randomFpid() }.toSet()
        assertEquals(1000, ids.size)
        ids.forEach { assertTrue(Validation.FPID.matches(it), it) }
    }

    @Test
    fun `every tenant file loads`() {
        val dir = FileTenantDirectory(File(System.getProperty("facepal.root"), "tenants").path)
        assertEquals(setOf("sbka", "sbkb", "sbkc"), dir.all().map { it.id }.toSet())
        assertTrue(dir.all().all { it.synthetic && !it.suspended })
    }
}
