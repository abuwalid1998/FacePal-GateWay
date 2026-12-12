package example.facepal.fpidvault.tenants

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.File

/** What the vault needs to know about a bank (K.4). A bank is a file in tenants/. */
data class Tenant(
    val id: String,
    val name: String,
    val synthetic: Boolean,
    val suspended: Boolean,
    val cell: String?,
    val android: AndroidApp? = null,
    val ios: IosApp? = null,
    /** The bank's product limits per currency (`risk.limits`), FacePal's own where the file sets none (ADR-0043). */
    val limits: Map<String, BankLimits> = FACEPAL_LIMITS,
)

/** Decimal strings, never floats: the most one payment and one day may move. */
data class BankLimits(val maxPayment: String, val maxDaily: String)

/**
 * FacePal's own limits, the ceiling any bank's file may only lower. The same figures as the risk
 * engine's `RiskPolicy.DEFAULT_LIMITS`; `TenantLimitsTest` keeps the two in step.
 */
val FACEPAL_LIMITS: Map<String, BankLimits> =
    mapOf(
        "ILS" to BankLimits("5000.00", "10000.00"),
        "USD" to BankLimits("1400.00", "2800.00"),
        "EUR" to BankLimits("1300.00", "2600.00"),
        "JOD" to BankLimits("1000.00", "2000.00"),
    )

/** The bank's Android app as attestations name it (ADR-0020). Digests are hex SHA-256 of the signing certificates. */
data class AndroidApp(val packageName: String, val signingCertSha256: Set<String>)

/** The bank's iOS app: `<team ID>.<bundle ID>`; development App Attest only for sandbox banks. */
data class IosApp(val appId: String, val allowDevelopment: Boolean)

fun interface TenantDirectory {
    fun find(id: String): Tenant?
}

/**
 * Reads every tenants/<id>.yaml once at start. The file name must match its id. A suspended
 * bank keeps its records but can enrol no one; only synthetic (sandbox) banks accept sandbox
 * attestations.
 */
class FileTenantDirectory(dir: String) : TenantDirectory {
    private val tenants: Map<String, Tenant> = load(File(dir))

    override fun find(id: String): Tenant? = tenants[id]

    fun all(): Collection<Tenant> = tenants.values

    private companion object {
        val PACKAGE = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
        val DIGEST = Regex("^[0-9a-f]{64}$")
        val APP_ID = Regex("^[A-Z0-9]{10}\\.[A-Za-z0-9.-]+$")

        fun android(n: JsonNode): AndroidApp? {
            if (n.isMissingNode || n.isNull) return null
            val pkg = n.path("package").asText()
            val digests = n.path("signing_cert_sha256").map { it.asText().lowercase().replace(":", "") }.toSet()
            require(PACKAGE.matches(pkg)) { "apps.android.package is not a package name" }
            require(
                digests.isNotEmpty() &&
                    digests.all {
                        DIGEST.matches(it)
                    },
            ) { "apps.android.signing_cert_sha256 must list hex SHA-256 digests" }
            return AndroidApp(pkg, digests)
        }

        fun ios(n: JsonNode): IosApp? {
            if (n.isMissingNode || n.isNull) return null
            val id = n.path("app_id").asText()
            require(APP_ID.matches(id)) { "apps.ios.app_id must be <team ID>.<bundle ID>" }
            return IosApp(id, n.path("allow_development").asBoolean(false))
        }

        val ID = Regex("^[a-z][a-z0-9]{1,39}$")

        /** `risk.limits.<currency>.max_payment` and `max_daily`; the risk engine checks they only lower FacePal's. */
        fun limits(n: JsonNode): Map<String, BankLimits> = FACEPAL_LIMITS.mapValues { (currency, facepal) ->
            val c = n.path(currency)
            BankLimits(c.path("max_payment").textValue() ?: facepal.maxPayment, c.path("max_daily").textValue() ?: facepal.maxDaily)
        }

        fun load(dir: File): Map<String, Tenant> {
            val files = dir.listFiles { f -> f.name.endsWith(".yaml") }?.sortedBy { it.name } ?: error("no tenants directory at $dir")
            val yaml = ObjectMapper(YAMLFactory())
            return files.associate { f ->
                val n: JsonNode = yaml.readTree(f)
                val id = n.path("id").asText()
                require(ID.matches(id) && f.name == "$id.yaml") { "tenant file ${f.name} must hold id ${f.nameWithoutExtension}" }
                id to
                    Tenant(
                        id = id,
                        name = n.path("name").asText(id),
                        synthetic = n.path("synthetic").asBoolean(false),
                        suspended = n.path("suspended").asBoolean(false),
                        cell = n.path("cell").textValue(),
                        android = android(n.path("apps").path("android")),
                        ios = ios(n.path("apps").path("ios")),
                        limits = limits(n.path("risk").path("limits")),
                    )
            }
        }
    }
}
