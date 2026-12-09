package example.facepal.transactionengine.payments

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.File

/** Where a merchant is paid: its bank, account and the bank's BIC. */
data class Creditor(val merchantId: String, val name: String, val tenantId: String, val iban: String, val bic: String)

fun interface CreditorDirectory {
    fun find(merchantId: String): Creditor?
}

/**
 * Merchants from the merchants file (sim/seed/data/merchants.yaml in the sandbox, the merchant
 * service from stage M) and BICs from the tenant files in tenants/. Read once at start.
 */
class FileCreditorDirectory(merchantsFile: String, tenantsDir: String) : CreditorDirectory {
    private val creditors: Map<String, Creditor>

    init {
        val yaml = ObjectMapper(YAMLFactory())
        val bics =
            (File(tenantsDir).listFiles { f -> f.name.endsWith(".yaml") } ?: error("no tenants at $tenantsDir"))
                .associate { f -> yaml.readTree(f).let { it.path("id").asText() to it.path("bic").asText() } }
        creditors =
            yaml.readTree(File(merchantsFile)).path("merchants").associate { m ->
                val bank = m.path("bank").asText()
                val id = m.path("id").asText()
                id to
                    Creditor(
                        id,
                        m.path("name").asText(),
                        bank,
                        m.path("iban").asText(),
                        bics[bank] ?: error("merchant $id: unknown bank $bank"),
                    )
            }
    }

    override fun find(merchantId: String): Creditor? = creditors[merchantId]
}
