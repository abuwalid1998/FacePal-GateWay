package example.facepal.trustengine.approval

import example.facepal.crypto.TestKeys
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.Base64

/** TX-06 (ADR-0076): the approval kept with a payment, checked again when someone opens it. */
class KeptApprovalTest {
    private val w = World()
    private val kept = KeptApproval { w.devices[it] }
    private val payment =
        w.request.let {
            RecordedPayment("sbka", it.id, it.tenantId, it.amount, it.currency, it.merchantId, it.terminalId, w.device.deviceId)
        }
    private val challenge = w.challenge(w.encode(w.evidenceRecord()))

    @Test
    fun `TX-06 a kept approval stays valid after its phone is revoked`() {
        val jws = w.sign(challenge)
        assertEquals(true, kept.check(jws, payment).signatureValid)
        w.devices[w.device.keyId] = w.device.copy(status = DeviceStatus.REVOKED)
        val r = kept.check(jws, payment)
        assertEquals(true, r.signatureValid)
        assertEquals(emptyList<String>(), r.differs)
        assertEquals("87.50", r.challenge!!.amount)
    }

    @Test
    fun `TX-06 a tampered approval is a signature that is not valid`() {
        val (h, p, s) = w.sign(challenge).split('.')
        val altered = String(Base64.getUrlDecoder().decode(p)).replace("87.50", "17.50")
        val tampered = "$h.${Base64.getUrlEncoder().withoutPadding().encodeToString(altered.toByteArray())}.$s"
        val r = kept.check(tampered, payment)
        assertEquals(false, r.signatureValid)
        assertEquals(listOf("amount"), r.differs)
        assertEquals(false, kept.check(w.sign(challenge, TestKeys.signer("key-dev-1", TestKeys.p256())), payment).signatureValid)
        assertEquals(KeptApproval.Result(false), kept.check("not.a.jws", payment))
    }

    @Test
    fun `TX-06 a payment that no longer says what was signed is named field by field`() {
        val r = kept.check(w.sign(challenge), payment.copy(amount = "870.50", merchantId = "mer_009"))
        assertEquals(true, r.signatureValid)
        assertEquals(listOf("amount", "merchant_id"), r.differs)
    }

    @Test
    fun `TX-06 a key nobody holds any more is said to be unknown, not invalid`() {
        val jws = w.sign(challenge)
        w.devices.clear()
        assertEquals(null, kept.check(jws, payment).signatureValid)
        w.devices[w.device.keyId] = w.device.copy(tenantId = "sbkc")
        assertEquals(false, kept.check(jws, payment).signatureValid)
    }
}
