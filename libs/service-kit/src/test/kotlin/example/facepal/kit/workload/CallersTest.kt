package example.facepal.kit.workload

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CallersTest {
    private val callers = Callers.load()
    private fun id(ns: String, sa: String, td: String = "facepal.sandbox") = SpiffeId(td, ns, sa)
    private val engine = id("cell-01", "transaction-engine")
    private val tokens = id("pci", "token-service")

    @Test
    fun `ASVS 1_9_2 a caller the file names for the path is allowed`() {
        assertTrue(callers.allows(engine, "/internal/v1/payments", id("cell-01", "payment-request")))
        assertTrue(callers.allows(engine, "/internal/v1/reconciliation/records", id("cell-01", "reconciliation")))
        assertTrue(callers.allows(engine, "/v1/payments/pay_1", id("edge", "cell-router")))
        assertTrue(callers.allows(engine, "/internal/v1/card-results", id("pci", "token-service")))
    }

    @Test
    fun `ASVS 1_2_2 a caller the file does not name for the path is refused`() {
        assertFalse(callers.allows(engine, "/internal/v1/payments", id("cell-01", "merchant-api")))
        assertFalse(callers.allows(engine, "/internal/v1/refunds", id("cell-01", "payment-request")))
        assertFalse(callers.allows(engine, "/v1/payments/pay_1", id("cell-01", "payment-request")))
    }

    @Test
    fun `ASVS 1_2_2 a workload of another cell is refused`() {
        assertFalse(callers.allows(engine, "/internal/v1/payments", id("cell-02", "payment-request")))
    }

    @Test
    fun `ASVS 1_2_2 a workload of another trust domain is refused`() {
        assertFalse(callers.allows(engine, "/internal/v1/payments", id("cell-01", "payment-request", "facepal.prod")))
    }

    @Test
    fun `ASVS 1_2_2 a service outside the cells accepts the named service from any cell`() {
        assertTrue(callers.allows(tokens, "/internal/v1/cards/card_1", id("cell-01", "fpid-vault")))
        assertTrue(callers.allows(tokens, "/internal/v1/cards", id("cell-07", "fpid-vault")))
        assertFalse(callers.allows(tokens, "/internal/v1/cards", id("pci", "fpid-vault")))
        assertFalse(callers.allows(tokens, "/internal/v1/cards", id("default", "fpid-vault")))
    }

    // W4-16 (ADR-0054): the ml namespace's models answer the risk engine of any cell only.
    @Test
    fun `ASVS 1_2_2 the ml zone answers the risk engine of any cell`() {
        val model = id("ml", "risk-model")
        assertEquals("ml", callers.zone("risk-model"))
        assertTrue(callers.allows(model, "/v2/models/facepal-risk/infer", id("cell-01", "risk-engine")))
        assertTrue(callers.allows(model, "/v2/models/facepal-risk/infer", id("cell-07", "risk-engine")))
        assertFalse(callers.allows(model, "/v2/models/facepal-risk/infer", id("cell-01", "payment-request")))
        assertFalse(callers.allows(model, "/v2/models/facepal-risk/infer", id("ml", "risk-engine")))
        assertTrue(callers.allows(id("ml", "feast-feature-server"), "/get-online-features", id("cell-02", "risk-engine")))
    }

    @Test
    fun `ASVS 1_2_2 a path not in the file is refused for every caller`() {
        assertFalse(callers.allows(engine, "/internal/v1/unknown", id("cell-01", "payment-request")))
        assertFalse(callers.allows(engine, "/actuator/env", id("edge", "cell-router")))
        assertFalse(callers.listed(engine, "/actuator/env"))
        assertTrue(callers.listed(engine, "/internal/v1/bank-results"))
        assertFalse(callers.allows(engine, "/internal/v1/bank-results", id("cell-01", "payment-request")))
    }

    @Test
    fun `paths match by whole segments`() {
        assertTrue(Callers.matches("/v1/**", "/v1/a/b"))
        assertFalse(Callers.matches("/v1/**", "/v1"))
        assertFalse(Callers.matches("/v1/**", "/v10/a"))
        assertTrue(Callers.matches("/internal/v1/payments/*/hold-decisions", "/internal/v1/payments/pay_1/hold-decisions"))
        assertFalse(Callers.matches("/internal/v1/payments/*/hold-decisions", "/internal/v1/payments//hold-decisions"))
        assertFalse(Callers.matches("/internal/v1/payments", "/internal/v1/payments/x"))
    }

    @Test
    fun `SPIFFE IDs of any other form are not read`() {
        assertEquals(id("cell-01", "x"), SpiffeId.parse("spiffe://facepal.sandbox/ns/cell-01/sa/x"))
        listOf(
            "https://facepal.sandbox/ns/cell-01/sa/x",
            "spiffe://facepal.sandbox/ns/cell-01/sa/x/y",
            "spiffe://facepal.sandbox/sa/x/ns/cell-01",
            "spiffe://u@facepal.sandbox/ns/a/sa/b",
            "spiffe://facepal.sandbox:8/ns/a/sa/b",
            "spiffe://facepal.sandbox/ns/a/sa/b?q",
            "spiffe://facepal.sandbox/ns/A/sa/b",
        ).forEach { assertNull(SpiffeId.parse(it), it) }
    }

    @Test
    fun `a malformed callers file is refused`() {
        assertThrows<IllegalArgumentException> { Callers.parse("services: { a: { zone: moon, paths: {} } }") }
        assertThrows<IllegalArgumentException> { Callers.parse("services: { a: { zone: cell, paths: { /x: [nowhere/y] } } }") }
    }
}
