package example.facepal.pos.app

import android.app.Application
import android.content.Context
import example.facepal.pos.LinkCheck
import example.facepal.pos.MerchantApi
import example.facepal.pos.Shop
import example.facepal.pos.Terminal

/**
 * The till's configuration, made once: the merchant API with the terminal's client certificate,
 * and the terminal itself (the vendor's binding, or the emulator terminal).
 */
class PosApp : Application() {
    lateinit var terminal: Terminal
        private set
    var api: MerchantApi? = null
        private set
    var initError: String? = null
        private set
    val linkCheck = LinkCheck(BuildConfig.LINK_HOSTS.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet())

    @Volatile var shop = Shop(BuildConfig.SHOP_NAME.ifBlank { "FacePal" }, null, BuildConfig.TERMINAL_ID)

    override fun onCreate() {
        super.onCreate()
        terminal = VendorTerminals.bind(this) ?: AndroidTerminal(this)
        if (BuildConfig.TERMINAL_ID.isBlank()) {
            initError = "pos.terminalId"
            return
        }
        val client = TerminalTls.client()
        if (client == null) {
            initError = "client certificate ${TerminalTls.ALIAS}"
            return
        }
        api = MerchantApi(BuildConfig.MERCHANT_API, BuildConfig.TERMINAL_ID, client = client)
        // The slip prints the terminal's registered location.
        Thread {
            runCatching { api!!.terminals().firstOrNull { it.id == BuildConfig.TERMINAL_ID } }
                .getOrNull()
                ?.let { shop = shop.copy(location = it.location) }
        }.start()
    }
}

/**
 * Binds the terminal vendor's SDK: `pos.vendorTerminal` names a class implementing [Terminal] with
 * a (Context) constructor, supplied by the acquirer's terminal team in their build. None: null.
 */
object VendorTerminals {
    fun bind(context: Context): Terminal? {
        val name = BuildConfig.VENDOR_TERMINAL.ifBlank { return null }
        return Class.forName(name).getConstructor(Context::class.java).newInstance(context) as Terminal
    }
}
