package example.facepal.fpidvault

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.io.File
import java.sql.Timestamp
import java.time.Instant

/**
 * RP-12 enrolment and re-enrolment (ADR-0050), worked out by hand for the weeks starting Monday
 * 2 and Monday 9 November 2026 (UTC):
 *
 * Week of the 2nd: fp_1 and fp_2 are new; fp_2 adds a second device, and fp_3 (enrolled in
 * October) adds one too: two devices added.
 * Week of the 9th: the bank asks fp_1 to enrol again and fp_1 does, on a new device; fp_4 is new.
 * fp_5 (the 16th) is after the period; sbkb's customer is another bank's.
 */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false"])
@AutoConfigureMockMvc
@Import(ApplicationTest.Fakes::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReportsTest(@Autowired val mvc: MockMvc, @Autowired val jdbc: JdbcClient, @Autowired val mapper: ObjectMapper) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "fpid_vault_reports")
            val vault = LocalVault.transitKey("fpid-vault")
            registry.add("fpid-vault.transit.address") { vault.address }
            registry.add("fpid-vault.transit.token-file") { vault.tokenFile }
            registry.add("fpid-vault.tenants-dir") { File(System.getProperty("facepal.root"), "tenants").path }
        }

        private fun at(s: String) = Timestamp.from(Instant.parse("2026-${s}Z"))
    }

    private fun fpid(id: String, created: String, tenant: String = "sbka", reenrolmentRequested: String? = null) = jdbc
        .sql(
            "INSERT INTO fpids (id, tenant_id, status, per_payment, per_day, limit_currency, idplus_verified_at, created_at, updated_at, " +
                "reenrolment_requested_at) VALUES (:id, :t, 'ACTIVE', '500.00', '2000.00', 'ILS', :c, :c, :c, :r)",
        ).param("id", id)
        .param("t", tenant)
        .param("c", at(created))
        .param("r", reenrolmentRequested?.let { at(it) })
        .update()

    private fun device(id: String, fpid: String, created: String, tenant: String = "sbka") = jdbc
        .sql(
            "INSERT INTO devices (id, key_id, fpid, tenant_id, status, platform, model, os_version, sdk_version, public_jwk, " +
                "attestation_type, attestation_sha256, created_at) VALUES (:id, :id, :fpid, :t, 'ACTIVE', 'android', 'Pixel 9', '16', " +
                "'1.0.0', '{}', 'sandbox', :sha, :c)",
        ).param("id", id)
        .param("fpid", fpid)
        .param("t", tenant)
        .param("sha", "0".repeat(64))
        .param("c", at(created))
        .update()

    @BeforeAll
    fun enrolments() {
        fpid("fp_rp_3", "10-20T10:00:00")
        device("dev_rp_4", "fp_rp_3", "10-20T10:00:00")
        fpid("fp_rp_1", "11-03T10:00:00", reenrolmentRequested = "11-10T09:00:00")
        device("dev_rp_1", "fp_rp_1", "11-03T10:00:00")
        fpid("fp_rp_2", "11-04T10:00:00")
        device("dev_rp_2", "fp_rp_2", "11-04T10:00:00")
        device("dev_rp_3", "fp_rp_2", "11-05T10:00:00")
        device("dev_rp_5", "fp_rp_3", "11-06T10:00:00")
        device("dev_rp_6", "fp_rp_1", "11-11T10:00:00")
        fpid("fp_rp_4", "11-12T10:00:00")
        device("dev_rp_7", "fp_rp_4", "11-12T10:00:00")
        fpid("fp_rp_5", "11-16T10:00:00")
        device("dev_rp_8", "fp_rp_5", "11-16T10:00:00")
        fpid("fp_rp_9", "11-03T10:00:00", tenant = "sbkb")
        device("dev_rp_9", "fp_rp_9", "11-03T10:00:00", tenant = "sbkb")
    }

    @Test
    fun `RP-12 enrolments per week, devices added to an existing FPID, re-enrolments, and the iDplus link`() {
        val body: Map<String, Any?> =
            mapper.readValue(
                mvc
                    .get("/internal/gateway/v1/reports/RP-12?from=2026-11-02&to=2026-11-15&time_zone=UTC") {
                        header("X-FacePal-Tenant", "sbka")
                    }.andExpect { status { isOk() } }
                    .andReturn()
                    .response.contentAsString,
            )
        assertEquals("RP-12", body["report_id"])
        assertEquals(
            listOf(
                "week_starting",
                "new_fpids",
                "idplus_linked",
                "idplus_not_linked",
                "devices_added",
                "reenrolments_requested",
                "devices_reenrolled",
            ),
            body["columns"],
        )
        // The vault enrols only iDplus-verified customers, so no FPID is without the link.
        assertEquals(
            listOf(
                listOf("2026-11-02", "2", "2", "0", "2", "0", "0"),
                listOf("2026-11-09", "1", "1", "0", "1", "1", "1"),
            ),
            body["rows"],
        )
    }

    @Test
    fun `RP-12 other reports are not the vault's, and no merchant filter applies`() {
        mvc
            .get("/internal/gateway/v1/reports/RP-01?from=2026-11-02&to=2026-11-15") { header("X-FacePal-Tenant", "sbka") }
            .andExpect { status { isNotFound() } }
        mvc
            .get("/internal/gateway/v1/reports/RP-12?from=2026-11-02&to=2026-11-15&merchant_id=mer_1") {
                header("X-FacePal-Tenant", "sbka")
            }.andExpect { status { isBadRequest() } }
        mvc
            .get("/internal/gateway/v1/reports/RP-12?from=2026-11-15&to=2026-11-02") { header("X-FacePal-Tenant", "sbka") }
            .andExpect { status { isBadRequest() } }
    }
}
