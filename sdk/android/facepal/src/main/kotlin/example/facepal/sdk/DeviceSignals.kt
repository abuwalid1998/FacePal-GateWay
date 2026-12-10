package example.facepal.sdk

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import example.facepal.sdk.core.DeviceCheck
import example.facepal.sdk.core.DeviceFacts
import java.io.File

/**
 * Cheap on-phone signals for the setup checks (customer journey A.4). They stop the obvious cases
 * early with a clear message; the assurance is the attestation, which the FPID vault verifies.
 */
object DeviceSignals {
    private val SU = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su", "/system/app/Superuser.apk", "/data/adb/magisk")

    fun facts(): DeviceFacts = DeviceFacts(
        model = "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(64),
        osVersion = Build.VERSION.RELEASE.take(20),
        rooted = rooted(),
        platform = "android",
    )

    fun check(context: Context, platformAttestation: Boolean): DeviceCheck =
        DeviceCheck(facts(), emulator(), attestationAvailable = !platformAttestation || attestationAvailable(context))

    fun rooted(): Boolean = Build.TAGS?.contains("test-keys") == true || SU.any { File(it).exists() }

    fun emulator(): Boolean = Build.FINGERPRINT.startsWith("generic") ||
        Build.FINGERPRINT.contains("emulator") ||
        Build.HARDWARE in setOf("goldfish", "ranchu") ||
        Build.MODEL.contains("Android SDK built for") ||
        Build.PRODUCT.startsWith("sdk") ||
        Build.PRODUCT.contains("emulator")

    private fun attestationAvailable(context: Context): Boolean {
        val pm = context.packageManager
        val keystore = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || pm.hasSystemFeature(PackageManager.FEATURE_HARDWARE_KEYSTORE)
        val play = try {
            pm.getPackageInfo("com.android.vending", 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
        return keystore && play
    }
}
