package example.facepal.pos

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class NdefTest {
    private val short = "https://pay.sandbox.facepal.example/r/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A?sig=abc"

    @Test
    fun `a short link is one short URI record with the https prefix code`() {
        val msg = Ndef.uriMessage(short)
        val rest = short.removePrefix("https://").toByteArray()
        assertEquals(0xD1.toByte(), msg[0]) // MB ME SR, TNF well-known
        assertEquals(1, msg[1].toInt()) // type length
        assertEquals(rest.size + 1, msg[2].toInt() and 0xFF)
        assertEquals('U'.code.toByte(), msg[3])
        assertEquals(0x04.toByte(), msg[4])
        assertArrayEquals(rest, msg.copyOfRange(5, msg.size))
    }

    @Test
    fun `a signed link longer than 255 bytes uses a long record`() {
        val long = short + "x".repeat(400)
        val msg = Ndef.uriMessage(long)
        assertEquals(0xC1.toByte(), msg[0])
        val len = ((msg[2].toInt() and 0xFF) shl 24) or ((msg[3].toInt() and 0xFF) shl 16) or
            ((msg[4].toInt() and 0xFF) shl 8) or (msg[5].toInt() and 0xFF)
        assertEquals(long.length - "https://".length + 1, len)
        assertEquals(Ndef.uriOf(msg), long)
    }

    @Test
    fun `only https links are presented`() {
        assertThrows(IllegalArgumentException::class.java) { Ndef.uriMessage("http://pay.facepal.example/r/x") }
    }

    @Test
    fun `a phone reads the link through the Type 4 tag commands`() {
        val tag = Type4Tag()
        // Nothing to read until a request is presented.
        assertEquals("6A82", hex(tag.process(apdu("00A4040007D276000085010100"))))
        tag.present(short)
        assertEquals("9000", hex(tag.process(apdu("00A4040007D276000085010100"))))
        assertEquals("9000", hex(tag.process(apdu("00A4000C02E103"))))
        val cc = tag.process(apdu("00B000000F"))
        assertEquals("000F20", hex(cc).substring(0, 6))
        assertEquals("0406E104", hex(cc).substring(14, 22))
        assertEquals("00FF9000", hex(cc).takeLast(8)) // read free, write never
        assertEquals("9000", hex(tag.process(apdu("00A4000C02E104"))))
        assertEquals(short, Type4Reader.readLink(tag::process))
        // A long signed link reads back whole too.
        val long = short + "&pad=" + "x".repeat(600)
        tag.present(long)
        assertEquals(long, Type4Reader.readLink(tag::process))
    }

    @Test
    fun `writes, unknown files and reads past the end are refused, and stop clears the tag`() {
        val tag = Type4Tag()
        tag.present(short)
        tag.process(apdu("00A4040007D276000085010100"))
        assertEquals("6A82", hex(tag.process(apdu("00A4000C02E105"))))
        tag.process(apdu("00A4000C02E104"))
        assertEquals("6982", hex(tag.process(apdu("00D6000003000000"))))
        assertEquals("6B00", hex(tag.process(apdu("00B0FFF001"))))
        assertEquals("6D00", hex(tag.process(apdu("00CA000000"))))
        assertEquals("6700", hex(tag.process(apdu("00B0"))))
        tag.stop()
        assertEquals("6A82", hex(tag.process(apdu("00A4040007D276000085010100"))))
    }

    @Test
    fun `selecting a file before the application is refused`() {
        val tag = Type4Tag()
        tag.present(short)
        assertEquals("6A82", hex(tag.process(apdu("00A4000C02E104"))))
        assertEquals("6986", hex(tag.process(apdu("00B0000002"))))
    }

    private fun apdu(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it) }
}
