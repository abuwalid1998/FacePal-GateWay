package example.facepal.fpidvault.tenants

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.File

/** What the vault needs to know about a bank (K.4). A bank is a file in tenants/. */
data class Tenant(val id: String, val name: String, val synthetic: Boolean, val suspended: Boolean, val cell: String?)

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
        val ID = Regex("^[a-z][a-z0-9]{1,39}$")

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
                    )
            }
        }
    }
}
