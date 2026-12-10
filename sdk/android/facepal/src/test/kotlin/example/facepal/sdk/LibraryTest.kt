package example.facepal.sdk

import android.content.Context
import android.content.res.Configuration
import android.security.keystore.KeyProperties
import androidx.test.core.app.ApplicationProvider
import example.facepal.facereader.mock.MockFaceReader
import example.facepal.sdk.core.EnrolmentReceipt
import example.facepal.sdk.core.FacePalEnvironment
import example.facepal.sdk.core.Messages
import example.facepal.sdk.ui.STRING_IDS
import example.facepal.sdk.ui.SetupActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LibraryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun inLanguage(lang: String): Context {
        val c = Configuration(context.resources.configuration)
        c.setLocale(Locale.forLanguageTag(lang))
        return context.createConfigurationContext(c)
    }

    @Test
    fun everyMessageHasWordsInArabicAndEnglish() {
        val en = inLanguage("en")
        val ar = inLanguage("ar")
        assertTrue(STRING_IDS.keys.containsAll(Messages.ALL))
        STRING_IDS.forEach { (key, id) ->
            assertTrue(key, en.getString(id).isNotBlank())
            assertTrue(key, ar.getString(id).isNotBlank())
        }
        assertNotEquals(en.getString(R.string.facepal_setup_consent), ar.getString(R.string.facepal_setup_consent))
        assertEquals("ادفع بنظرة", ar.getString(R.string.facepal_confirm_title))
        // Arguments work in both languages.
        assertTrue(ar.getString(R.string.facepal_confirm_merchant, "مقهى يافا").contains("مقهى يافا"))
        assertEquals(
            Configuration.SCREENLAYOUT_LAYOUTDIR_RTL,
            ar.resources.configuration.screenLayout and Configuration.SCREENLAYOUT_LAYOUTDIR_MASK,
        )
    }

    @Test
    fun theStoreSealsEveryValueAndBindsItToItsName() {
        val prefs = context.getSharedPreferences("store-test", Context.MODE_PRIVATE)
        val store = SecureStore(prefs, TestCipher())
        store.put("accounts", """[{"reference":"acct_tok_secret"}]""")
        assertEquals("""[{"reference":"acct_tok_secret"}]""", store.get("accounts"))
        val file = File(context.applicationInfo.dataDir, "shared_prefs/store-test.xml")
        if (file.exists()) assertFalse(file.readText().contains("acct_tok_secret"))
        assertFalse(prefs.getString("accounts", "")!!.contains("acct_tok"))
        // A sealed value copied under another name does not open.
        prefs.edit().putString("device_id", prefs.getString("accounts", null)).commit()
        assertNull(store.get("device_id"))
        prefs.edit().putString("fpid", "not base64 !").commit()
        assertNull(store.get("fpid"))
        store.put("accounts", null)
        assertNull(store.get("accounts"))
    }

    @Test
    fun onlySecureHardwareKeysAreAccepted() {
        assertEquals("strongbox", KeyStorage.of(KeyProperties.SECURITY_LEVEL_STRONGBOX, true))
        assertEquals("tee", KeyStorage.of(KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT, false))
        assertEquals("strongbox", KeyStorage.of(KeyStorage.LEGACY_SECURE, true))
        assertEquals("tee", KeyStorage.of(KeyStorage.LEGACY_SECURE, false))
        assertNull(KeyStorage.of(KeyProperties.SECURITY_LEVEL_SOFTWARE, false))
        assertNull(KeyStorage.of(KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE, true))
        assertNull(KeyStorage.of(KeyProperties.SECURITY_LEVEL_UNKNOWN, false))
    }

    @Test
    fun sandboxAttestationIsRefusedOutsideSandboxEnvironments() {
        val production = FacePalEnvironment.custom("https://api.test", "pay.test", sandboxAttestation = false)
        val forwarder = example.facepal.sdk.core.EnrolmentForwarder { _, _ -> EnrolmentReceipt("fp_x", "dev_x") }
        assertThrows(IllegalArgumentException::class.java) {
            FacePalConfig("sbka", production, forwarder, AttestationMode.Sandbox, MockFaceReader())
        }
        assertThrows(IllegalArgumentException::class.java) {
            FacePalConfig("sbka", production, forwarder, AttestationMode.PlayIntegrity(1), MockFaceReader(), language = "fr")
        }
        FacePalConfig("sbka", production, forwarder, AttestationMode.PlayIntegrity(1), MockFaceReader(), language = "ar")
    }

    @Test
    fun limitsAreReadAsExactDecimals() {
        assertEquals("200.00", SetupActivity.parse("200", "1000.5", "ILS")!!.perPayment.amount)
        assertEquals("1000.50", SetupActivity.parse("200", "1000.5", "ILS")!!.perDay.amount)
        assertNull(SetupActivity.parse("200.001", "1000", "ILS"))
        assertNull(SetupActivity.parse("abc", "1000", "ILS"))
        assertNull(SetupActivity.parse("300", "200", "ILS"))
        assertNull(SetupActivity.parse("-1", "200", "ILS"))
    }
}
