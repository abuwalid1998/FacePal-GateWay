package example.facepal.pos

import java.time.Instant
import java.util.Collections

/**
 * The terminal vendor's SDK, behind an interface (stage Q prompt): the acquirer's terminal team
 * binds each vendor (customer display, contactless reader in card emulation, printer) to it; the
 * emulator below stands in on a phone, an emulator and in tests.
 */
interface Terminal {
    /** Null when the reader cannot emulate a tag: the till then offers the QR and the phone number only. */
    val nfc: NfcPresenter?
    val display: CustomerDisplay

    /** Null when there is no printer: the result screen offers the slip on screen instead. */
    val printer: Printer?
}

/** Presents the request link as an NDEF tag (NFC Forum Type 4) until [stop]. */
interface NfcPresenter {
    fun present(link: String)

    fun stop()
}

/** The screen the customer looks at. */
interface CustomerDisplay {
    /** Tap or scan: the amount, the QR and how long the request lives. */
    fun showRequest(amount: Money, qr: QrMatrix, expiresAt: Instant)

    /** Request to phone: the amount and the masked number the request went to. */
    fun showSentToPhone(amount: Money, maskedAlias: String, expiresAt: Instant)

    fun clear()
}

fun interface Printer {
    fun print(slip: Slip)
}

/**
 * A terminal in software. Its tag answers real Type 4 commands ([tag]), so the Android app can
 * hand it to a HostApduService and a phone held to the device reads the link; everything shown or
 * printed is kept in [events] for tests and the command-line test terminal.
 */
class EmulatorTerminal(hasNfc: Boolean = true, hasPrinter: Boolean = true, private val onEvent: (Event) -> Unit = {}) : Terminal {
    sealed interface Event {
        data class Presented(val link: String) : Event

        data object NfcStopped : Event

        data class Shown(val amount: Money, val qr: QrMatrix, val expiresAt: Instant) : Event

        data class SentToPhone(val amount: Money, val maskedAlias: String) : Event

        data object Cleared : Event

        data class Printed(val slip: Slip) : Event
    }

    val tag = Type4Tag()
    val events: MutableList<Event> = Collections.synchronizedList(mutableListOf())

    private fun emit(e: Event) {
        events += e
        onEvent(e)
    }

    override val nfc: NfcPresenter? =
        if (!hasNfc) {
            null
        } else {
            object : NfcPresenter {
                override fun present(link: String) {
                    tag.present(link)
                    emit(Event.Presented(link))
                }

                override fun stop() {
                    tag.stop()
                    emit(Event.NfcStopped)
                }
            }
        }

    override val display =
        object : CustomerDisplay {
            override fun showRequest(amount: Money, qr: QrMatrix, expiresAt: Instant) = emit(Event.Shown(amount, qr, expiresAt))

            override fun showSentToPhone(amount: Money, maskedAlias: String, expiresAt: Instant) =
                emit(Event.SentToPhone(amount, maskedAlias))

            override fun clear() = emit(Event.Cleared)
        }

    override val printer: Printer? = if (hasPrinter) Printer { emit(Event.Printed(it)) } else null
}
