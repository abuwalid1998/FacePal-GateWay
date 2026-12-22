package example.facepal.fpidvault

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.fpidvault.tenants.FACEPAL_LIMITS
import example.facepal.fpidvault.tenants.FileTenantDirectory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID

/** gateway-v1 Customers served by the vault (CU-01 to CU-06, ADR-0043), and what the trust engine then sees. */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false"])
@AutoConfigureMockMvc
@Import(ApplicationTest.Fakes::class)
class CustomersTest(@Autowired val mvc: MockMvc, @Autowired val mapper: ObjectMapper) {
    companion object {
        /** The risk engine's getBankLimits (ADR-0079); down until a test gives it an answer. */
        @Volatile var liveLimits: String? = null
        private val risk = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/internal/v1/risk/limits") { x ->
                val answer = liveLimits.takeIf { x.requestHeaders.getFirst("X-FacePal-Tenant") == "sbka" }?.toByteArray()
                x.responseHeaders.add("Content-Type", "application/json")
                x.sendResponseHeaders(if (answer == null) 503 else 200, answer?.size?.toLong() ?: -1)
                answer?.let { x.responseBody.write(it) }
                x.close()
            }
            start()
        }

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "fpid_vault_customers")
            val vault = LocalVault.transitKey("fpid-vault")
            registry.add("fpid-vault.transit.address") { vault.address }
            registry.add("fpid-vault.transit.token-file") { vault.tokenFile }
            registry.add("fpid-vault.tenants-dir") { File(System.getProperty("facepal.root"), "tenants").path }
            registry.add("fpid-vault.risk-engine-url") { "http://127.0.0.1:${risk.address.port}" }
            registry.add("fpid-vault.attestation.allow-sandbox") { "true" }
        }

        const val BASE = "/internal/gateway/v1/customers"
    }

    private fun json(r: ResultActionsDsl): JsonNode = mapper.readTree(r.andReturn().response.contentAsString)

    /** Enrols a customer on [device] (or adds the device to [fpid]); answers the FPID. */
    private fun enrol(device: TestDevice = TestDevice(), customer: String = "cust-" + UUID.randomUUID(), fpid: String? = null): String {
        val body =
            mutableMapOf<String, Any>(
                "customer_ref" to customer,
                "idplus_verified" to true,
                "device" to mapOf(
                    "platform" to "android",
                    "model" to "Pixel 9",
                    "os_version" to "16",
                    "sdk_version" to "1.0.0",
                    "public_key" to device.publicKey(),
                    "key_storage" to "strongbox",
                    "attestation" to mapOf("type" to "sandbox", "token" to "sandbox.${device.keyId}"),
                ),
                "liveness_evidence" to "eyJ2ZXIiOjF9",
                "consent" to
                    mapOf("accepted_at" to "2026-12-09T10:00:00Z", "wording_version" to "consent-ar-en-1.0", "app_version" to "5.12.0"),
                "accounts" to
                    listOf(mapOf("type" to "iburaq_alias", "reference" to "alias-secret-${UUID.randomUUID()}", "label" to "Current")),
                "limits" to mapOf("per_payment" to "500.00", "per_day" to "2000.00", "currency" to "ILS"),
            )
        fpid?.let { body["fpid"] = it }
        val r =
            mvc.post("/v1/enrolments") {
                header("X-FacePal-Tenant", "sbka")
                header("Idempotency-Key", UUID.randomUUID().toString())
                contentType = MediaType.APPLICATION_JSON
                content = mapper.writeValueAsString(body)
            }.andExpect { status { isCreated() } }
        return json(r)["fpid"].asText()
    }

    private fun profile(fpid: String, tenant: String = "sbka") = mvc.get("$BASE/$fpid") { header("X-FacePal-Tenant", tenant) }

    private fun lookup(device: TestDevice): JsonNode = json(
        mvc.get("/internal/v1/devices/by-key/${device.keyId}").andExpect {
            status { isOk() }
        },
    )

    private fun write(
        method: String,
        path: String,
        body: Any?,
        actor: String? = "u_maker",
        checker: String? = null,
        key: String? = UUID.randomUUID().toString(),
    ): ResultActionsDsl {
        val build: org.springframework.test.web.servlet.MockHttpServletRequestDsl.() -> Unit = {
            header("X-FacePal-Tenant", "sbka")
            key?.let { header("Idempotency-Key", it) }
            actor?.let {
                header("X-FacePal-Actor-Sub", it)
                header("X-FacePal-Actor-Base", "FRA")
            }
            checker?.let {
                header("X-FacePal-Checker-Sub", it)
                header("X-FacePal-Checker-Base", "FRM")
            }
            body?.let {
                contentType = MediaType.APPLICATION_JSON
                content = mapper.writeValueAsString(it)
            }
        }
        return when (method) {
            "POST" -> mvc.post("$BASE/$path", dsl = build)
            "PATCH" -> mvc.patch("$BASE/$path", dsl = build)
            else -> mvc.delete("$BASE/$path", dsl = build)
        }
    }

    @Test
    fun `CU-01 CU-02 the profile shows token references, devices and the limit ceiling, never a reference`() {
        val device = TestDevice()
        val fpid = enrol(device)
        val raw = profile(fpid).andExpect { status { isOk() } }.andReturn().response.contentAsString
        val p = mapper.readTree(raw)
        assertEquals("ACTIVE", p["status"].asText())
        assertEquals("verified", p["idplus_link"].asText())
        assertEquals("2026-12-09T10:00:00Z", p["consent_at"].asText())
        assertEquals("""{"per_payment":"500.00","per_day":"2000.00","currency":"ILS"}""", p["limits"].toString())
        // Sandbox Bank A keeps FacePal's 5,000 / 10,000 ILS; the iBURAQ launch caps are lower.
        assertEquals(
            """{"per_payment":"1000.00","per_day":"4000.00","currency":"ILS","iburaq_per_payment":"1000.00","iburaq_per_day":"4000.00"}""",
            p["limit_caps"].toString(),
        )
        val d = p["devices"][0]
        assertEquals(device.keyId, d["key_id"].asText())
        assertEquals(
            listOf("ACTIVE", "Pixel 9", "16", "1.0.0", "android"),
            listOf("status", "model", "os", "sdk_version", "platform").map {
                d[it].asText()
            },
        )
        assertEquals("sandbox", d["attestations"][0]["type"].asText())
        assertEquals(64, d["attestations"][0]["sha256"].asText().length)
        val m = p["payment_methods"][0]
        assertEquals(setOf("id", "type", "label", "is_default"), m.fieldNames().asSequence().toSet())
        assertFalse(raw.contains("alias-secret") || raw.contains("cust-"), "no customer or account reference")
        assertFalse(raw.contains("sandbox.${device.keyId}"), "the attestation's digest, never the token")
        profile(fpid, tenant = "sbkb").andExpect { status { isNotFound() } }
        profile("fp_NOTAREALONE").andExpect { status { isNotFound() } }
    }

    @Test
    fun `CU-03 a customer block stops the next approval and lifting it needs a different checker`() {
        val device = TestDevice()
        val fpid = enrol(device)
        val b = json(
            write("POST", "$fpid/blocks", mapOf("scope" to "customer", "reason_code" to "FRAUD_SUSPECTED", "reason" to "case fcs_1"))
                .andExpect { status { isCreated() } },
        )
        assertEquals("FRAUD_SUSPECTED", b["reason_code"].asText())
        assertTrue(b["active"].asBoolean())
        val l = lookup(device)
        assertEquals("SUSPENDED", l["status"].asText())
        assertEquals("FACEPAL_BLOCKED", l["refusal"].asText())
        assertEquals(0, l["account_refs"].size(), "no references while blocked")
        assertEquals("BLOCKED", json(profile(fpid))["status"].asText())
        write("POST", "$fpid/blocks", mapOf("scope" to "customer", "reason" to "again")).andExpect { status { isConflict() } }

        val id = b["id"].asText()
        write("DELETE", "$fpid/blocks/$id", null).andExpect { status { isForbidden() } }
        write("DELETE", "$fpid/blocks/$id", null, checker = "u_maker").andExpect { status { isForbidden() } }
        write("DELETE", "$fpid/blocks/$id", null, checker = "u_checker").andExpect { status { isNoContent() } }
        write("DELETE", "$fpid/blocks/$id", null, checker = "u_checker").andExpect { status { isNoContent() } }
        assertEquals("ACTIVE", lookup(device)["status"].asText())
        val after = json(profile(fpid))
        assertEquals("ACTIVE", after["status"].asText())
        assertFalse(after["blocks"][0]["active"].asBoolean())
        assertEquals("u_maker", after["blocks"][0]["lifted_by"].asText())
        write("DELETE", "$fpid/blocks/blk_NONE", null, checker = "u_checker").andExpect { status { isNotFound() } }
    }

    @Test
    fun `CU-03 a device block stops that device only, with OTHER when no reason code is sent`() {
        val first = TestDevice()
        val second = TestDevice()
        val customer = "cust-" + UUID.randomUUID()
        val fpid = enrol(first, customer)
        enrol(second, customer, fpid)
        val deviceId = lookup(first)["device_id"].asText()
        val b =
            json(
                write("POST", "$fpid/blocks", mapOf("scope" to "device", "device_id" to deviceId, "reason" to "lost")).andExpect {
                    status { isCreated() }
                },
            )
        assertEquals("OTHER", b["reason_code"].asText())
        assertEquals("FACEPAL_BLOCKED", lookup(first)["refusal"].asText())
        assertEquals("ACTIVE", lookup(second)["status"].asText())
        val p = json(profile(fpid))
        assertEquals("ACTIVE", p["status"].asText())
        assertEquals("BLOCKED", p["devices"].first { it["id"].asText() == deviceId }["status"].asText())

        write("POST", "$fpid/blocks", mapOf("scope" to "device", "reason" to "x")).andExpect { status { isBadRequest() } }
        val stranger = lookup(TestDevice().also { enrol(it) })["device_id"].asText()
        write("POST", "$fpid/blocks", mapOf("scope" to "device", "device_id" to stranger, "reason" to "x")).andExpect {
            status { isNotFound() }
        }
        write("POST", "$fpid/blocks", mapOf("scope" to "customer", "reason" to "x", "expires_at" to "2020-01-01T00:00:00Z"))
            .andExpect { status { isBadRequest() } }
        write("POST", "$fpid/blocks", mapOf("scope" to "customer", "reason" to "x", "face" to "no")).andExpect { status { isBadRequest() } }
        write("POST", "$fpid/blocks", mapOf("scope" to "customer", "reason" to "x"), actor = null).andExpect { status { isForbidden() } }
        write("POST", "$fpid/blocks", mapOf("scope" to "customer", "reason" to "x"), key = null).andExpect { status { isBadRequest() } }
    }

    @Test
    fun `CU-04 a limit the fraud centre lowered is the ceiling at once, the bank's file while the risk engine is away`() {
        val fpid = enrol()
        fun change() = write(
            "PATCH",
            "$fpid/limits",
            mapOf("per_payment" to "400.00", "per_day" to "900.00", "currency" to "ILS"),
            checker = "u_checker",
        )
        liveLimits = """{"limits":{"ILS":{"max_payment":"300.00","max_daily":"900.00"}}}"""
        try {
            assertEquals("300.00", json(profile(fpid))["limit_caps"]["per_payment"].asText())
            val refused = json(change().andExpect { status { isUnprocessableEntity() } })
            assertEquals("LIMIT_ABOVE_BANK_LIMIT", refused["code"].asText())
        } finally {
            liveLimits = null
        }
        change().andExpect { status { isOk() } }
    }

    @Test
    fun `CU-02 a device shows when it was last used, without the face checks`() {
        val device = TestDevice()
        val fpid = enrol(device)
        assertFalse(json(profile(fpid))["devices"][0].has("last_used_at"))
        lookup(device)
        val first = json(profile(fpid))["devices"][0]["last_used_at"].asText()
        lookup(device)
        assertEquals(first, json(profile(fpid))["devices"][0]["last_used_at"].asText(), "written once an hour at most")
    }

    @Test
    fun `CU-04 limits stay within the bank's limits and the iBURAQ caps, refused with the ceiling named`() {
        val device = TestDevice()
        val fpid = enrol(device)
        fun limits(pp: String, pd: String, cur: String = "ILS", checker: String? = "u_checker") =
            write("PATCH", "$fpid/limits", mapOf("per_payment" to pp, "per_day" to pd, "currency" to cur), checker = checker)

        val cap = json(limits("1500.00", "3000.00").andExpect { status { isUnprocessableEntity() } })
        assertEquals("LIMIT_ABOVE_IBURAQ_CAP", cap["code"].asText())
        assertTrue(cap["detail"].asText().contains("1000.00 ILS per payment"), cap["detail"].asText())
        // JOD has no iBURAQ cap configured: FacePal's 1,000 / 2,000 JOD bound it.
        assertEquals(
            "LIMIT_ABOVE_BANK_LIMIT",
            json(
                limits("1500.00", "1500.00", "JOD").andExpect {
                    status { isUnprocessableEntity() }
                },
            )["code"].asText(),
        )
        assertEquals(
            "LIMIT_CURRENCY_NOT_SUPPORTED",
            json(
                limits("10.00", "20.00", "GBP").andExpect {
                    status { isUnprocessableEntity() }
                },
            )["code"].asText(),
        )
        limits("600.00", "500.00").andExpect { status { isBadRequest() } }
        limits("600", "900.00").andExpect { status { isBadRequest() } }
        limits("600.00", "3000.00", checker = null).andExpect { status { isForbidden() } }
        limits("600.00", "3000.00", checker = "u_maker").andExpect { status { isForbidden() } }

        val p = json(limits("800.00", "3000.00").andExpect { status { isOk() } })
        assertEquals("""{"per_payment":"800.00","per_day":"3000.00","currency":"ILS"}""", p["limits"].toString())
        assertEquals("""{"per_payment":"800.00","per_day":"3000.00","currency":"ILS"}""", lookup(device)["limits"].toString())
    }

    @Test
    fun `CU-06 a re-enrolment refuses the devices enrolled before it until each enrols again`() {
        val old = TestDevice()
        val customer = "cust-" + UUID.randomUUID()
        val fpid = enrol(old, customer)
        write("POST", "$fpid/re-enrolments", mapOf("reason" to "")).andExpect { status { isBadRequest() } }
        val p = json(write("POST", "$fpid/re-enrolments", mapOf("reason" to "face changed after surgery")).andExpect { status { isOk() } })
        assertTrue(p.has("reenrolment_requested_at"))
        assertEquals("REENROLMENT_REQUIRED", p["devices"][0]["status"].asText())
        val l = lookup(old)
        assertEquals("SUSPENDED", l["status"].asText())
        assertEquals("REENROLMENT_REQUIRED", l["refusal"].asText())

        val renewed = TestDevice()
        Thread.sleep(5) // the new enrolment is later than the request
        enrol(renewed, customer, fpid)
        assertEquals("ACTIVE", lookup(renewed)["status"].asText())
        assertEquals("REENROLMENT_REQUIRED", lookup(old)["refusal"].asText())
        assertEquals("ACTIVE", json(profile(fpid))["status"].asText())
    }

    @Test
    fun `the bank limits come from the tenant file and FacePal's agree with the risk engine's`() {
        val tenants = FileTenantDirectory(File(System.getProperty("facepal.root"), "tenants").path)
        assertEquals("3000.00", tenants.find("sbkb")!!.limits.getValue("ILS").maxPayment)
        assertEquals("6000.00", tenants.find("sbkb")!!.limits.getValue("ILS").maxDaily)
        assertEquals(FACEPAL_LIMITS, tenants.find("sbkc")!!.limits)
        val risk = File(
            System.getProperty("facepal.root"),
            "services/risk-engine/src/main/kotlin/example/facepal/riskengine/policy/RiskPolicy.kt",
        ).readText()
        val figures = Regex("\"([A-Z]{3})\" to limits\\(\"([0-9.]+)\", \"([0-9.]+)\"").findAll(risk).associate {
            it.groupValues[1] to
                (it.groupValues[2] to it.groupValues[3])
        }
        assertEquals(FACEPAL_LIMITS.mapValues { it.value.maxPayment to it.value.maxDaily }, figures)
    }
}
