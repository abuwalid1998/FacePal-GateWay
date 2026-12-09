package example.facepal.paymentrequest.merchants

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.io.File

data class Merchant(
    val id: String,
    val name: String,
    /** The merchant's bank: the tenant that may create requests for it. */
    val tenantId: String,
    val terminals: Set<String>,
    val city: String? = null,
    val categoryCode: String? = null,
)

/** Who may be paid. Stage M replaces the file with the merchant API's onboarding records. */
fun interface MerchantDirectory {
    fun find(merchantId: String): Merchant?
}

/** Reads the sandbox merchants file (sim/seed/data/merchants.yaml). */
class FileMerchantDirectory(path: String) : MerchantDirectory {
    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Entry(
        val id: String,
        val name: String,
        val bank: String,
        val terminals: List<String> = emptyList(),
        val mcc: String? = null,
        val city: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class Root(val merchants: List<Entry> = emptyList())

    private val byId: Map<String, Merchant> =
        ObjectMapper(YAMLFactory())
            .registerKotlinModule()
            .readValue<Root>(File(path))
            .merchants
            .associate { it.id to Merchant(it.id, it.name, it.bank, it.terminals.toSet(), it.city ?: cityFrom(it.name), it.mcc) }

    override fun find(merchantId: String) = byId[merchantId]

    // Sandbox names end with the city ("Sandbox Corner Grocery Ramallah").
    private fun cityFrom(name: String) = name.substringAfterLast(' ').takeIf { it.isNotBlank() }
}
