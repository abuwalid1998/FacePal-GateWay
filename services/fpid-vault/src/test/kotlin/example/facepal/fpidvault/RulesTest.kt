package example.facepal.fpidvault

import example.facepal.fpidvault.enrolment.AttestationResult
import example.facepal.fpidvault.enrolment.Enrolments
import example.facepal.fpidvault.enrolment.SandboxOnlyAttestation
import example.facepal.fpidvault.enrolment.Validation
import example.facepal.fpidvault.tenants.FileTenantDirectory
import example.facepal.fpidvault.tenants.Tenant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class RulesTest {
    private val sandbox = Tenant("sbka", "Sandbox Bank A", synthetic = true, suspended = false, cell = "cell-01")
    private val real = Tenant("bnka", "Bank A", synthetic = false, suspended = false, cell = "cell-02")

    @Test
    fun `sandbox attestations are for sandbox banks and name the key`() {
        val v = SandboxOnlyAttestation()
        assertEquals(AttestationResult.Passed("sandbox"), v.verify("sandbox", "sandbox.k1", "k1", sandbox))
        assertEquals("ATTESTATION_FAILED", (v.verify("sandbox", "sandbox.k2", "k1", sandbox) as AttestationResult.Refused).code)
        assertEquals("ATTESTATION_NOT_ALLOWED", (v.verify("sandbox", "sandbox.k1", "k1", real) as AttestationResult.Refused).code)
        assertEquals("ATTESTATION_UNSUPPORTED", (v.verify("app_attest", "x", "k1", real) as AttestationResult.Refused).code)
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
