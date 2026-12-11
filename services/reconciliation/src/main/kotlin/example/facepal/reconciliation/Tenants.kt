package example.facepal.reconciliation

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.File

data class Bank(val id: String, val bic: String, val cell: String)

/** The banks this service reconciles, from the tenant files (`tenants/<id>.yaml`). */
class Tenants(private val banks: Map<String, Bank>) {
    fun find(id: String): Bank? = banks[id]

    val ids: Set<String> get() = banks.keys

    companion object {
        fun load(dir: String, cell: String): Tenants {
            val yaml = ObjectMapper(YAMLFactory()).configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            val files = File(dir).listFiles { f -> f.name.endsWith(".yaml") }.orEmpty()
            val banks =
                files
                    .map { yaml.readTree(it) }
                    .map { Bank(it.path("id").asText(), it.path("bic").asText(), it.path("cell").asText()) }
                    .filter { it.id.isNotEmpty() && it.bic.isNotEmpty() && (cell.isEmpty() || it.cell == cell) }
                    .associateBy { it.id }
            return Tenants(banks)
        }
    }
}
