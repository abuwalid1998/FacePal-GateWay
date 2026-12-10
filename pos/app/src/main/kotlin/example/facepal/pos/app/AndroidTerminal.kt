package example.facepal.pos.app

import android.content.Context
import android.content.pm.PackageManager
import android.nfc.cardemulation.HostApduService
import android.os.Bundle
import example.facepal.pos.CustomerDisplay
import example.facepal.pos.Money
import example.facepal.pos.NfcPresenter
import example.facepal.pos.Printer
import example.facepal.pos.QrMatrix
import example.facepal.pos.Terminal
import example.facepal.pos.Type4Tag
import java.time.Instant

/** The one tag this app presents; the HCE service answers phones from it. */
object PresentedTag {
    val tag = Type4Tag()
}

/**
 * The emulator terminal on an Android device (stage Q prompt): the tag through host card
 * emulation when the device has it, the till's own screen as the customer display, and no
 * printer (the result screen shows the slip).
 */
class AndroidTerminal(context: Context) : Terminal {
    @Volatile var screen: CustomerDisplay? = null

    override val nfc: NfcPresenter? =
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)) {
            object : NfcPresenter {
                override fun present(link: String) = PresentedTag.tag.present(link)

                override fun stop() = PresentedTag.tag.stop()
            }
        } else {
            null
        }

    override val display =
        object : CustomerDisplay {
            override fun showRequest(amount: Money, qr: QrMatrix, expiresAt: Instant) {
                screen?.showRequest(amount, qr, expiresAt)
            }

            override fun showSentToPhone(amount: Money, maskedAlias: String, expiresAt: Instant) {
                screen?.showSentToPhone(amount, maskedAlias, expiresAt)
            }

            override fun clear() {
                screen?.clear()
            }
        }

    override val printer: Printer? = null
}

/** Answers a phone held to the terminal with the presented request link (NFC Forum Type 4 tag). */
class FacePalTagService : HostApduService() {
    override fun processCommandApdu(commandApdu: ByteArray, extras: Bundle?): ByteArray = PresentedTag.tag.process(commandApdu)

    override fun onDeactivated(reason: Int) = Unit
}
