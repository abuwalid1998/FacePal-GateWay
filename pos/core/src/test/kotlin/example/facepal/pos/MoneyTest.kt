package example.facepal.pos

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.Locale

class MoneyTest {
    @Test
    fun `the keypad builds amounts from minor units without floats`() {
        assertEquals(Money("87.50", "ILS"), Money.fromKeypad("8750", "ILS"))
        assertEquals(Money("0.05", "ILS"), Money.fromKeypad("005", "ILS"))
        assertNull(Money.fromKeypad("0", "ILS"))
        assertNull(Money.fromKeypad("", "ILS"))
        assertNull(Money.fromKeypad("12a", "ILS"))
        assertNull(Money.fromKeypad("1".repeat(15), "ILS"))
    }

    @Test
    fun `amounts compare exactly and reject floats in disguise`() {
        assertThrows(IllegalArgumentException::class.java) { Money("87.5", "ILS") }
        assertThrows(IllegalArgumentException::class.java) { Money("1e3", "ILS") }
        assertThrows(IllegalArgumentException::class.java) { Money("10.00", "ils") }
        assertEquals(true, Money("10.00", "ILS") <= Money("10.00", "ILS"))
        assertEquals(true, Money("9.99", "ILS") < Money("10.00", "ILS"))
        assertThrows(IllegalArgumentException::class.java) { Money("9.99", "ILS") < Money("10.00", "JOD") }
    }

    @Test
    fun `display follows the screen language`() {
        assertEquals("ILS 87.50", Money("87.50", "ILS").display(Locale.ENGLISH))
        assertEquals("٨٧٫٥٠ ILS", Money("87.50", "ILS").display(Locale.forLanguageTag("ar")))
    }
}
