package example.facepal.pos

import java.io.ByteArrayOutputStream

/**
 * The NDEF message a phone reads at the till: one URI record holding the signed request link
 * (customer journey Part B, "Tap and look"). No Android Application Record: each bank's app claims
 * the link host through App Links or Universal Links, so the tag never names an app.
 */
object Ndef {
    private const val HTTPS = 0x04 // URI identifier code for "https://" (NFC Forum URI RTD)

    fun uriMessage(uri: String): ByteArray {
        require(uri.startsWith("https://")) { "only https links are presented" }
        val payload = byteArrayOf(HTTPS.toByte()) + uri.removePrefix("https://").toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        val short = payload.size < 256
        // MB=1 ME=1 CF=0 SR=short IL=0 TNF=0x01 (well-known)
        out.write(if (short) 0xD1 else 0xC1)
        out.write(1)
        if (short) {
            out.write(payload.size)
        } else {
            for (shift in intArrayOf(24, 16, 8, 0)) out.write((payload.size ushr shift) and 0xFF)
        }
        out.write('U'.code)
        out.write(payload)
        return out.toByteArray()
    }

    /** Reads back [uriMessage]'s link; for tests and the emulator. */
    fun uriOf(message: ByteArray): String {
        val header = message[0].toInt() and 0xFF
        val short = header and 0x10 != 0
        var i = 2
        val len =
            if (short) {
                message[i++].toInt() and 0xFF
            } else {
                var n = 0
                repeat(4) { n = (n shl 8) or (message[i++].toInt() and 0xFF) }
                n
            }
        require(message[1].toInt() == 1 && message[i].toInt() == 'U'.code) { "not a URI record" }
        i++
        require(message[i].toInt() == HTTPS) { "not an https link" }
        return "https://" + String(message, i + 1, len - 1, Charsets.UTF_8)
    }
}

/**
 * An NFC Forum Type 4 Tag (version 2.0) answered by the terminal in card emulation: the Android
 * app hands every command APDU from its HostApduService to [process]. Read-only: the phone can
 * read the presented link and nothing else, and nothing can be written to the tag.
 */
class Type4Tag {
    @Volatile private var file: ByteArray? = null
    private var appSelected = false
    private var selected: ByteArray? = null

    /** Present one request link until [stop] or the next [present]. */
    @Synchronized
    fun present(link: String) {
        val msg = Ndef.uriMessage(link)
        require(msg.size <= MAX_NDEF) { "link too long for the tag" }
        file = byteArrayOf((msg.size ushr 8).toByte(), msg.size.toByte()) + msg
        appSelected = false
        selected = null
    }

    @Synchronized
    fun stop() {
        file = null
        appSelected = false
        selected = null
    }

    @Synchronized
    fun process(apdu: ByteArray): ByteArray {
        if (apdu.size < 4) return SW_WRONG_LENGTH
        val ins = apdu[1].toInt() and 0xFF
        val p1 = apdu[2].toInt() and 0xFF
        val p2 = apdu[3].toInt() and 0xFF
        return when (ins) {
            0xA4 -> select(apdu, p1, p2)
            0xB0 -> read(apdu, (p1 shl 8) or p2)
            0xD6 -> SW_SECURITY
            else -> SW_INS
        }
    }

    private fun select(apdu: ByteArray, p1: Int, p2: Int): ByteArray {
        if (apdu.size < 5) return SW_WRONG_LENGTH
        val lc = apdu[4].toInt() and 0xFF
        if (apdu.size < 5 + lc) return SW_WRONG_LENGTH
        val data = apdu.copyOfRange(5, 5 + lc)
        val current = file
        return when {
            p1 == 0x04 && p2 == 0x00 && data.contentEquals(AID) -> {
                if (current == null) return SW_NOT_FOUND
                appSelected = true
                selected = null
                SW_OK
            }
            p1 == 0x00 && p2 == 0x0C && appSelected && current != null -> when {
                data.contentEquals(CC_ID) -> {
                    selected = cc()
                    SW_OK
                }
                data.contentEquals(NDEF_ID) -> {
                    selected = current
                    SW_OK
                }
                else -> SW_NOT_FOUND
            }
            else -> SW_NOT_FOUND
        }
    }

    private fun read(apdu: ByteArray, offset: Int): ByteArray {
        val f = selected ?: return SW_NO_EF
        if (apdu.size != 5) return SW_WRONG_LENGTH
        val le = (apdu[4].toInt() and 0xFF).let { if (it == 0) 256 else it }
        if (offset >= f.size) return SW_WRONG_OFFSET
        val end = minOf(f.size, offset + le)
        return f.copyOfRange(offset, end) + SW_OK
    }

    private fun cc(): ByteArray = byteArrayOf(
        0x00, 0x0F, // CCLEN
        0x20, // mapping version 2.0
        0x00, MLE.toByte(), // MLe: largest R-APDU data
        0x00, 0x34, // MLc: largest C-APDU data
        0x04, 0x06, // NDEF File Control TLV
        0xE1.toByte(), 0x04, // NDEF file ID
        (MAX_NDEF ushr 8).toByte(), MAX_NDEF.toByte(), // largest NDEF file
        0x00, // read access: free
        0xFF.toByte(), // write access: never
    )

    companion object {
        val AID = byteArrayOf(0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01)
        private val CC_ID = byteArrayOf(0xE1.toByte(), 0x03)
        private val NDEF_ID = byteArrayOf(0xE1.toByte(), 0x04)
        private const val MLE = 0xFF
        private const val MAX_NDEF = 0x0800
        val SW_OK = byteArrayOf(0x90.toByte(), 0x00)
        private val SW_NOT_FOUND = byteArrayOf(0x6A, 0x82.toByte())
        private val SW_SECURITY = byteArrayOf(0x69, 0x82.toByte())
        private val SW_NO_EF = byteArrayOf(0x69, 0x86.toByte())
        private val SW_WRONG_OFFSET = byteArrayOf(0x6B, 0x00)
        private val SW_WRONG_LENGTH = byteArrayOf(0x67, 0x00)
        private val SW_INS = byteArrayOf(0x6D, 0x00)
    }
}

/**
 * Reads a Type 4 tag's link the way a phone does: select the NDEF application, read the capability
 * container, select the NDEF file and read it in [chunk]-byte parts. The test terminal uses it to
 * prove the tag it presents can be read; tests use it against [Type4Tag].
 */
object Type4Reader {
    fun readLink(transceive: (ByteArray) -> ByteArray, chunk: Int = 0x3B): String {
        expectOk(transceive(byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, 0x07) + Type4Tag.AID + byteArrayOf(0x00)))
        expectOk(transceive(hex("00A4000C02E103")))
        val cc = expectOk(transceive(hex("00B000000F")))
        require(cc.size == 15 && cc[7] == 0x04.toByte()) { "no NDEF file in the capability container" }
        expectOk(transceive(byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, cc[9], cc[10])))
        val nlen = expectOk(transceive(hex("00B0000002")))
        val size = ((nlen[0].toInt() and 0xFF) shl 8) or (nlen[1].toInt() and 0xFF)
        val out = java.io.ByteArrayOutputStream()
        var offset = 2
        while (offset < size + 2) {
            val n = minOf(chunk, size + 2 - offset)
            out.write(expectOk(transceive(byteArrayOf(0x00, 0xB0.toByte(), (offset ushr 8).toByte(), offset.toByte(), n.toByte()))))
            offset += n
        }
        return Ndef.uriOf(out.toByteArray())
    }

    private fun expectOk(r: ByteArray): ByteArray {
        require(r.size >= 2 && r[r.size - 2] == 0x90.toByte() && r[r.size - 1] == 0x00.toByte()) { "tag refused a command" }
        return r.copyOfRange(0, r.size - 2)
    }

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
