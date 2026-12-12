package example.facepal.trustengine

import example.facepal.crypto.TestKeys
import example.facepal.trustengine.approval.CustomerLimits
import example.facepal.trustengine.approval.DeviceStatus
import example.facepal.trustengine.devices.HttpDeviceDirectory
import example.facepal.trustengine.tenants.TenantThresholds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import java.io.File
import java.math.BigDecimal

class SupportTest {
    @Test
    fun `device keys come from the FPID vault, unknown keys are null, private keys are refused`() {
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        val directory = HttpDeviceDirectory("http://vault", builder)
        val jwk = TestKeys.signer("key-dev-1").publicJwk
        val record =
            """{"device_id":"dev_1","key_id":"key-dev-1","tenant_id":"sbka","fpid":"fp_1","status":"REVOKED",""" +
                """"public_jwk":${jwk.toJSONString()},"account_refs":["acct_tok_A1"]}"""
        server.expect(
            requestTo("http://vault/internal/v1/devices/by-key/key-dev-1"),
        ).andRespond(withSuccess(record, MediaType.APPLICATION_JSON))
        server.expect(requestTo("http://vault/internal/v1/devices/by-key/nobody")).andRespond(withStatus(HttpStatus.NOT_FOUND))
        val private = TestKeys.p256().let {
            com.nimbusds.jose.jwk.ECKey.Builder(
                com.nimbusds.jose.jwk.Curve.P_256,
                it.public as java.security.interfaces.ECPublicKey,
            ).privateKey(it.private).build()
        }
        server.expect(
            requestTo("http://vault/internal/v1/devices/by-key/leaky"),
        ).andRespond(withSuccess(record.replace(jwk.toJSONString(), private.toJSONString()), MediaType.APPLICATION_JSON))
        server.expect(requestTo("http://vault/internal/v1/devices/by-key/down")).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE))

        val device = directory.byKeyId("key-dev-1")!!
        assertEquals(DeviceStatus.REVOKED, device.status)
        assertNull(device.refusal)
        assertNull(device.limits)
        assertEquals(jwk.toECPublicKey(), device.publicKey)
        assertNull(directory.byKeyId("nobody"))
        assertThrows(IllegalArgumentException::class.java) { directory.byKeyId("leaky") }
        assertThrows(IllegalStateException::class.java) { directory.byKeyId("down") }
    }

    @Test
    fun `CU-03 CU-04 the vault's refusal and the customer's limits are read`() {
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        val jwk = TestKeys.signer("key-dev-2").publicJwk
        val record =
            """{"device_id":"dev_2","key_id":"key-dev-2","tenant_id":"sbka","fpid":"fp_2","status":"SUSPENDED",""" +
                """"public_jwk":${jwk.toJSONString()},"account_refs":[],"refusal":"FACEPAL_BLOCKED",""" +
                """"limits":{"per_payment":"500.00","per_day":"2000.00","currency":"ILS"}}"""
        server.expect(
            requestTo("http://vault/internal/v1/devices/by-key/key-dev-2"),
        ).andRespond(withSuccess(record, MediaType.APPLICATION_JSON))
        val device = HttpDeviceDirectory("http://vault", builder).byKeyId("key-dev-2")!!
        assertEquals(DeviceStatus.SUSPENDED, device.status)
        assertEquals("FACEPAL_BLOCKED", device.refusal)
        assertEquals(CustomerLimits("500.00", "2000.00", "ILS"), device.limits)
    }

    @Test
    fun `thresholds come from each tenant file, with defaults`() {
        val dir = File(System.getProperty("facepal.root") ?: "../..", "tenants").path
        val source = TenantThresholds.load(dir, TrustProperties.DefaultThresholds())
        assertEquals(BigDecimal("0.92"), source.forTenant("sbkc").minMatch)
        assertEquals(BigDecimal("0.90"), source.forTenant("no-such-bank").minMatch)
    }
}
