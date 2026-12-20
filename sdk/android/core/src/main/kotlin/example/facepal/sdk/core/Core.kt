package example.facepal.sdk.core

import java.io.IOException
import java.security.interfaces.ECPublicKey

/** Small persistent store the platform provides (Android: app-private, Keystore-encrypted). */
interface CoreStore {
    fun get(name: String): String?

    fun put(name: String, value: String?)
}

/**
 * The SDK's state for one bank: FacePal's keys, the bank's signed settings, and the enrolled
 * device. Platform code wraps it; every rule lives here.
 */
class FacePalCore(
    val env: FacePalEnvironment,
    val tenantId: String,
    val api: FacePalApi,
    private val store: CoreStore,
    val sdkVersion: String,
    /** Model, OS and root state, for evidence records. */
    val deviceFacts: DeviceFacts,
    private val now: () -> Long,
) {
    @Volatile private var jwks: Jwks? = null

    @Volatile private var jwksFetchedAt = 0L

    /** FacePal's keys; an unknown key ID refetches the JWKS at most once a minute (key rotation). */
    val keys = KeySource { kid -> key(kid) }

    private fun key(kid: String?): ECPublicKey? {
        jwks?.key(kid)?.let { return it }
        if (now() - jwksFetchedAt < 60 && jwks != null) return null
        return try {
            api.jwks().also {
                jwks = it
                jwksFetchedAt = now()
            }.key(kid)
        } catch (e: IOException) {
            null
        }
    }

    val installId: String
        get() = store.get(INSTALL_ID) ?: B64.url(java.security.SecureRandom().generateSeed(16)).also { store.put(INSTALL_ID, it) }

    /** The held settings, re-verified on read so a tampered store is noticed. */
    fun settings(): SdkSettings? {
        val jws = store.get(SETTINGS) ?: return null
        return try {
            SdkSettings.verify(jws, tenantId, keys, now(), null)
        } catch (e: SettingsRefused) {
            null
        }
    }

    /** Fetches the bank's settings; keeps the held copy if the new one is refused or unreachable. */
    fun refreshSettings(): SdkSettings? {
        val held = settings()
        return try {
            SdkSettings.verify(api.sdkSettings(tenantId), tenantId, keys, now(), held).also { store.put(SETTINGS, it.jws) }
        } catch (e: SettingsRefused) {
            held
        } catch (e: IOException) {
            held
        } catch (e: FacePalProblem) {
            held
        }
    }

    /**
     * The cohort the bank's app names for the customer signed in now, such as staff; null for
     * none. Kept in memory only, so it never outlives the bank's own sign-in (ADR-0058).
     */
    @Volatile var cohort: String? = null
        set(v) {
            field = Cohort.check(v)
        }

    fun availability(): Availability = Availability.of(settings(), now(), sdkVersion, installId, env.floors, cohort)

    fun links() = LinkVerifier(env.linkHost, keys, now)

    var deviceId: String?
        get() = store.get(DEVICE_ID)
        set(v) = store.put(DEVICE_ID, v)

    var fpid: String?
        get() = store.get(FPID)
        set(v) = store.put(FPID, v)

    /** The accounts the customer linked, as token references with their labels. */
    var accounts: List<AccountLink>
        get() = store.get(ACCOUNTS)?.let { AccountsCodec.decode(it) } ?: emptyList()
        set(v) = store.put(ACCOUNTS, AccountsCodec.encode(v))

    /** Switch-off on the phone: forget the device and accounts; the platform deletes the key and template. */
    fun forget() {
        listOf(DEVICE_ID, FPID, ACCOUNTS).forEach { store.put(it, null) }
    }

    companion object {
        const val INSTALL_ID = "install_id"
        const val SETTINGS = "settings_jws"
        const val DEVICE_ID = "device_id"
        const val FPID = "fpid"
        const val ACCOUNTS = "accounts"
    }
}

internal object AccountsCodec {
    fun encode(list: List<AccountLink>): String = list.joinToString(",", "[", "]") { a ->
        "{\"type\":${quote(a.type)},\"reference\":${quote(a.reference)},\"label\":${a.label?.let {
            quote(it)
        } ?: "null"},\"default\":${a.default}}"
    }

    fun decode(s: String): List<AccountLink> = (JSON.parseToJsonElement(s) as kotlinx.serialization.json.JsonArray).map {
        val o = it as kotlinx.serialization.json.JsonObject
        AccountLink(o.str("type")!!, o.str("reference")!!, o.str("label"), o.bool("default") ?: false)
    }
}
