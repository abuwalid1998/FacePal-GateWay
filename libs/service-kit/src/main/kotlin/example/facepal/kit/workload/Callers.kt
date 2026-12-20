package example.facepal.kit.workload

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.net.URI
import java.security.cert.X509Certificate

/** A workload's SPIFFE ID, spiffe://<trust domain>/ns/<namespace>/sa/<service account> (ADR-0011). */
data class SpiffeId(val trustDomain: String, val namespace: String, val serviceAccount: String) {
    override fun toString() = "spiffe://$trustDomain/ns/$namespace/sa/$serviceAccount"

    companion object {
        private val NAME = Regex("^[a-z0-9]([a-z0-9.-]{0,61}[a-z0-9])?$")

        /** Parses a SPIFFE ID of FacePal's form, or null when it is anything else. */
        fun parse(value: String): SpiffeId? {
            val uri = runCatching { URI(value) }.getOrNull() ?: return null
            if (uri.scheme != "spiffe" ||
                uri.rawQuery != null ||
                uri.rawFragment != null ||
                uri.rawUserInfo != null ||
                uri.port != -1
            ) {
                return null
            }
            val td = uri.host ?: return null
            val parts = (uri.rawPath ?: return null).split("/")
            if (parts.size != 5 || parts[0] != "" || parts[1] != "ns" || parts[3] != "sa") return null
            if (!listOf(td, parts[2], parts[4]).all { NAME.matches(it) }) return null
            return SpiffeId(td, parts[2], parts[4])
        }

        /** The certificate's SPIFFE ID: exactly one URI name, and it must be one (X509-SVID rules). */
        fun of(cert: X509Certificate): SpiffeId? {
            val uris = cert.subjectAlternativeNames.orEmpty().filter { it[0] == 6 }.map { it[1] as String }
            return uris.singleOrNull()?.let { parse(it) }
        }
    }
}

/**
 * contracts/callers.yaml (ADR-0052): who may call which paths of each service. Copied into this
 * library's build as facepal/callers.yaml, so a service always enforces the file it was built with.
 */
class Callers(private val services: Map<String, Service>) {
    data class Service(val zone: String, val paths: List<Pair<String, List<String>>>)

    fun zone(service: String): String? = services[service]?.zone

    /** Whether [caller] may call [path] of [self]. Unknown services and unlisted paths are refused. */
    fun allows(self: SpiffeId, path: String, caller: SpiffeId): Boolean {
        if (caller.trustDomain != self.trustDomain) return false
        val service = services[self.serviceAccount] ?: return false
        return service.paths.any { (pattern, callers) -> matches(pattern, path) && callers.any { named(it, service.zone, self, caller) } }
    }

    /** Whether [path] is listed for [self] at all (a test runner may call listed paths only). */
    fun listed(self: SpiffeId, path: String): Boolean = services[self.serviceAccount]?.paths?.any { matches(it.first, path) } == true

    private fun named(entry: String, zone: String, self: SpiffeId, caller: SpiffeId): Boolean {
        val (callerZone, account) = entry.split("/", limit = 2).let { it[0] to it[1] }
        if (caller.serviceAccount != account) return false
        return when (callerZone) {
            "cell" -> if (zone == "cell") caller.namespace == self.namespace else CELL.matches(caller.namespace)
            "pci", "edge" -> caller.namespace == callerZone
            else -> false
        }
    }

    companion object {
        val CELL = Regex("^cell-[0-9]{2,}$")
        private val ZONES = setOf("cell", "pci", "edge", "ml") // ml answers only (ADR-0054)
        private val ENTRY = Regex("^(cell|pci|edge)/[a-z0-9-]+$")

        fun matches(pattern: String, path: String): Boolean {
            val want = pattern.split("/")
            val got = path.split("/")
            if (want.last() == "**") {
                val head = want.dropLast(1)
                return got.size > head.size && head.indices.all { head[it] == "*" && got[it].isNotEmpty() || head[it] == got[it] }
            }
            return want.size == got.size && want.indices.all { want[it] == "*" && got[it].isNotEmpty() || want[it] == got[it] }
        }

        fun load(): Callers {
            val text = Callers::class.java.getResourceAsStream("/facepal/callers.yaml")?.use { it.readAllBytes().decodeToString() }
                ?: error("facepal/callers.yaml is missing from the build")
            return parse(text)
        }

        @Suppress("UNCHECKED_CAST")
        fun parse(text: String): Callers {
            val root = Yaml(SafeConstructor(LoaderOptions())).load<Map<String, Any?>>(text)
            val services = (root["services"] as Map<String, Map<String, Any?>>).mapValues { (name, s) ->
                val zone = s["zone"] as String
                require(zone in ZONES) { "$name: zone $zone" }
                val paths = (s["paths"] as Map<String, List<String>?>).map { (p, c) ->
                    require(p.startsWith("/")) { "$name: path $p" }
                    val callers = c.orEmpty()
                    require(callers.all { ENTRY.matches(it) }) { "$name $p: callers $callers" }
                    p to callers
                }
                Service(zone, paths)
            }
            return Callers(services)
        }
    }
}
