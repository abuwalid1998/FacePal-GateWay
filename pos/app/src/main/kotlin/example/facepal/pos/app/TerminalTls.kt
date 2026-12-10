package example.facepal.pos.app

import okhttp3.OkHttpClient
import java.net.Socket
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager

/**
 * The terminal's client certificate for mTLS to the merchant API. The key is made in the Android
 * Keystore and its certificate installed there by the acquirer's terminal management; the key
 * never leaves the device and this app never sees it.
 */
object TerminalTls {
    const val ALIAS = "facepal-terminal"

    fun client(): OkHttpClient? {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(ALIAS)) return null
        val chain = ks.getCertificateChain(ALIAS)?.filterIsInstance<X509Certificate>()?.toTypedArray() ?: return null
        val key = ks.getKey(ALIAS, null) as? PrivateKey ?: return null
        val km =
            object : X509KeyManager {
                override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = ALIAS

                override fun getCertificateChain(alias: String?) = if (alias == ALIAS) chain else null

                override fun getPrivateKey(alias: String?) = if (alias == ALIAS) key else null

                override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)

                override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = null

                override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = null
            }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
        val tm = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        val ctx = SSLContext.getInstance("TLS").apply { init(arrayOf(km), arrayOf(tm), null) }
        return OkHttpClient.Builder().sslSocketFactory(ctx.socketFactory, tm).build()
    }
}
