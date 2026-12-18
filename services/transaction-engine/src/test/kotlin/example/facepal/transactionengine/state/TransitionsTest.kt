package example.facepal.transactionengine.state

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.assertThrows
import java.io.File

/**
 * L.1: tests generated from the table. Every ordered pair of states is a test, so each allowed
 * and each forbidden transition is covered; a new state adds its row and column automatically.
 */
class TransitionsTest {
    @TestFactory
    fun `every pair of states`(): List<DynamicTest> = State.entries.flatMap { from ->
        State.entries.map { to ->
            val allowed = Transitions.allowed(from, to)
            DynamicTest.dynamicTest("$from to $to is ${if (allowed) "allowed" else "forbidden"}") {
                if (allowed) {
                    Transitions.check(from, to)
                } else {
                    val e = assertThrows<ForbiddenTransition> { Transitions.check(from, to) }
                    assertEquals(from, e.from)
                    assertEquals(to, e.to)
                }
            }
        }
    }

    @Test
    fun `the code table equals the design document's`() {
        val doc = File(System.getProperty("facepal.root"), "docs/design/solution-design.md").readText()
        val block = doc.substringAfter("Allowed transitions").substringAfter("```text").substringBefore("```")
        val fromDoc =
            block
                .lines()
                .filter { "->" in it }
                .associate { line ->
                    val (from, to) = line.split("->")
                    State.valueOf(from.trim()) to
                        to.substringBefore('(').split('|').map { State.valueOf(it.trim().substringBefore(' ')) }.toSet()
                }
        val nonTerminal = Transitions.ALLOWED.filterValues { it.isNotEmpty() }
        assertEquals(nonTerminal, fromDoc)
    }

    @Test
    fun `terminal states are the outcomes`() {
        assertEquals(
            setOf(State.DECLINED, State.EXPIRED, State.CANCELLED, State.REFUNDED),
            State.entries.filter { it.terminal }.toSet(),
        )
        assertFalse(State.FINAL.terminal, "a final payment can still be refunded")
    }

    @Test
    fun `EX-02 a rejected payment can only be submitted again, never credited without the bank`() {
        // ADR-0047: the retry of a technical reject is a new instruction, so it starts at SUBMITTED.
        assertEquals(setOf(State.SUBMITTED), Transitions.next(State.REJECTED))
        assertFalse(State.REJECTED.terminal)
        assertTrue(
            State.entries.filter { Transitions.allowed(it, State.SUBMITTED) }.toSet() ==
                setOf(State.AUTHORISED, State.SUBMITTED, State.REJECTED),
        )
    }

    @Test
    fun `money never moves backwards`() {
        // Once the bank has sent pacs.008, the payment cannot be declined, expired or cancelled.
        for (s in listOf(State.SENT, State.UNKNOWN, State.CREDITED, State.FINAL)) {
            for (t in listOf(State.DECLINED, State.EXPIRED, State.CANCELLED, State.AUTHORISED, State.SUBMITTED)) {
                assertFalse(Transitions.allowed(s, t), "$s to $t")
            }
        }
        // Nothing reaches CREDITED without going through SENT or UNKNOWN.
        val intoCredited = State.entries.filter { Transitions.allowed(it, State.CREDITED) }.toSet()
        assertEquals(setOf(State.SENT, State.UNKNOWN), intoCredited)
    }

    @Test
    fun `timers match design 4_5`() {
        assertEquals(120L, Transitions.TIMEOUTS.getValue(State.CREATED).seconds)
        assertEquals(900L, Transitions.TIMEOUTS.getValue(State.HELD).seconds)
        assertEquals(10L, Transitions.TIMEOUTS.getValue(State.SUBMITTED).seconds)
        assertEquals(10L, Transitions.TIMEOUTS.getValue(State.SENT).seconds)
        assertEquals(listOf(10L, 30L, 60L), Transitions.INQUIRIES_AFTER_SEND.map { it.seconds })
        assertTrue(Transitions.TIMEOUTS.keys.none { it.terminal })
    }
}
