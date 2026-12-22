package example.facepal.crypto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** ADR-0090: Vault is trusted through the platform's CA for it, and through nothing else. */
class VaultHttpTest {
    @Test
    fun `B1 Vault over TLS is used only when its own CA is given`() {
        val vault = LocalVault.tls
        vault.post("/v1/transit/keys/tls-test", """{"derived":true}""")
        val trusted = VaultTransit(vault.address, vault.tokenFile, "tls-test", http = vaultHttpClient(vault.caFile))
        assertEquals("ref", trusted.decrypt(trusted.encrypt("ref", "c"), "c"))

        val stranger = VaultTransit(vault.address, vault.tokenFile, "tls-test", http = vaultHttpClient(""))
        assertThrows<VaultUnavailable> { stranger.encrypt("ref", "c") }
        assertThrows<java.io.IOException> { vaultHttpClient("/no/such/ca.crt") }
    }
}
