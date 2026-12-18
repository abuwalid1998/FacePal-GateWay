package example.facepal.transactionengine.state

import java.time.Duration

/**
 * The payment states of docs/design/solution-design.md section 4.5 (ADR-0006). Red zone: any
 * change needs a superseding ADR and a security review. Tests are generated from [Transitions]:
 * every pair of states is checked, allowed and forbidden alike.
 */
enum class State {
    CREATED,
    AUTHORISED,
    HELD,
    SUBMITTED,
    SENT,
    UNKNOWN,
    CREDITED,
    FINAL,
    DECLINED,
    REJECTED,
    EXPIRED,
    CANCELLED,
    REFUNDED,
    ;

    /** No transition leaves a terminal state. */
    val terminal: Boolean get() = Transitions.next(this).isEmpty()
}

class ForbiddenTransition(val from: State, val to: State) : IllegalStateException("payment cannot go from $from to $to")

object Transitions {
    /** The single source of truth for what may follow what. */
    val ALLOWED: Map<State, Set<State>> =
        mapOf(
            State.CREATED to setOf(State.AUTHORISED, State.HELD, State.DECLINED, State.EXPIRED, State.CANCELLED),
            State.HELD to setOf(State.AUTHORISED, State.DECLINED),
            State.AUTHORISED to setOf(State.SUBMITTED),
            // SUBMITTED -> SUBMITTED: EX-10 retry with the same idempotency key.
            State.SUBMITTED to setOf(State.SENT, State.DECLINED, State.SUBMITTED),
            State.SENT to setOf(State.CREDITED, State.REJECTED, State.UNKNOWN),
            // UNKNOWN -> UNKNOWN: the next pacs.028 inquiry.
            State.UNKNOWN to setOf(State.CREDITED, State.REJECTED, State.UNKNOWN),
            State.CREDITED to setOf(State.FINAL, State.REFUNDED),
            State.FINAL to setOf(State.REFUNDED),
            State.DECLINED to emptySet(),
            // REJECTED -> SUBMITTED: EX-02, a technical reject sent again once, within 30 minutes,
            // with the same approval and end-to-end ID (ADR-0047). The engine checks the code, the
            // count and the window before this transition.
            State.REJECTED to setOf(State.SUBMITTED),
            State.EXPIRED to emptySet(),
            State.CANCELLED to emptySet(),
            State.REFUNDED to emptySet(),
        )

    /**
     * How long a payment may stay in a state before the engine acts (design 4.5). States absent
     * here have no timer: AUTHORISED is submitted at once; CREDITED waits for reconciliation.
     */
    val TIMEOUTS: Map<State, Duration> =
        mapOf(
            State.CREATED to Duration.ofSeconds(120), // -> EXPIRED
            State.HELD to Duration.ofMinutes(15), // -> DECLINED (BR-06)
            State.SUBMITTED to Duration.ofSeconds(10), // -> SUBMITTED again, same key (EX-10)
            State.SENT to Duration.ofSeconds(10), // -> UNKNOWN, first pacs.028 (BR-01)
        )

    /** pacs.028 status inquiries, measured from the moment the bank sent pacs.008 (BR-02). */
    val INQUIRIES_AFTER_SEND: List<Duration> = listOf(Duration.ofSeconds(10), Duration.ofSeconds(30), Duration.ofSeconds(60))

    fun next(from: State): Set<State> = ALLOWED.getValue(from)

    fun allowed(from: State, to: State): Boolean = to in next(from)

    fun check(from: State, to: State) {
        if (!allowed(from, to)) throw ForbiddenTransition(from, to)
    }

    init {
        require(ALLOWED.keys == State.entries.toSet()) { "every state needs a row" }
    }
}
