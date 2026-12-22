// Package adapter is the boundary between the FacePal connector and a bank's payment
// orchestrator (stage O, ADR-0019). The connector has verified the instruction (signature,
// audience, expiry, replay) before an adapter sees it; the adapter only translates it for the
// bank, which still runs its own limits, fraud checks and ledger.
//
// An adapter must be idempotent by IdempotencyKey: FacePal repeats an instruction it got no
// answer to, with a new jti but the same key, and the bank must not move money twice.
package adapter

import (
	"context"
	"errors"
	"io"
)

// Instruction is a payment, or a refund when OriginalEndToEndID is set (ADR-0017): then the bank
// finds both accounts from the original transfer and the account fields are empty.
type Instruction struct {
	IdempotencyKey     string
	PaymentID          string
	EndToEndID         string
	DebtorRef          string // the account token the bank issued at enrolment (fpid_bank_ref)
	CreditorIBAN       string
	CreditorBIC        string
	CreditorName       string
	Amount             string // decimal string, never a float
	Currency           string // ISO 4217
	StepUpConfirmed    bool
	OriginalEndToEndID string
}

// Answer is what the bank says. Instruction: SENT, DECLINED or STEP_UP_REQUIRED. Inquiry: SENT,
// CREDITED or REJECTED. Cancellation: CANCELLED or the instruction's current status. Recall: SENT
// (asked of the creditor's bank, no answer yet), ACCEPTED (the money is back), REJECTED or DECLINED,
// with the reason.
type Answer struct {
	Status     string `json:"status"`
	ReasonCode string `json:"reason_code,omitempty"`
}

var (
	// ErrUnknownInstruction: the bank has never seen this payment.
	ErrUnknownInstruction = errors.New("unknown instruction")
	// ErrUnavailable: no answer, or the bank failed; nothing is known, FacePal asks again.
	ErrUnavailable = errors.New("orchestrator unavailable")
	// ErrRefused: the bank refused the request as malformed; a bug on one side, never retried.
	ErrRefused = errors.New("orchestrator refused the request")
)

// Adapter is implemented once per orchestrator. Methods are called concurrently.
type Adapter interface {
	Instruct(ctx context.Context, in Instruction) (Answer, error)
	Inquire(ctx context.Context, paymentID, idempotencyKey string) (Answer, error)
	Cancel(ctx context.Context, paymentID, idempotencyKey string) (Answer, error)
}

// Recaller is optional (ADR-0047): an adapter whose orchestrator can ask the creditor's bank to
// return a credited transfer (camt.056) implements it. FacePal asks again with the same key until
// the answer is final; the bank must send one request per key. Without it the connector answers
// DECLINED with reason NARR.
type Recaller interface {
	Recall(ctx context.Context, paymentID, originalEndToEndID, reasonCode, idempotencyKey string) (Answer, error)
}

// Message is one ISO 20022 message the bank exchanged for a transfer. RawXML is the message as it
// crossed the wire: neither the adapter nor the connector reformats it (TX-05).
type Message struct {
	Type       string `json:"type"`      // pacs.008, pacs.002, pacs.028, camt.056 or camt.029
	Direction  string `json:"direction"` // sent or received, seen from the bank
	Timestamp  string `json:"timestamp"` // RFC 3339, with an offset
	StatusCode string `json:"status_code,omitempty"`
	RawXML     string `json:"raw_xml"`
}

// Messages is optional (ADR-0075): an adapter whose orchestrator keeps the ISO 20022 messages of a
// FacePal transfer implements it, oldest first. The bank's dashboard shows them; FacePal keeps no
// copy, so they are asked for each time. Without it the connector answers MESSAGES_NOT_OFFERED.
type Messages interface {
	Messages(ctx context.Context, paymentID string) ([]Message, error)
}

// Records is optional (ADR-0035): an adapter whose orchestrator lists the FacePal transfers the
// bank debited on a business date implements it, and the connector forwards the list to FacePal
// for reconciliation. The list is CSV with the header
// end_to_end_id,amount,currency,status,booked_at; status BOOKED or REJECTED; booked_at RFC 3339
// with an offset. bic names the bank, for an orchestrator that serves more than one. Errors are
// ErrUnavailable (try later) or ErrRefused.
type Records interface {
	Records(ctx context.Context, date, bic string) (io.ReadCloser, error)
}

// RecordsHeader is the first line of a Records list.
const RecordsHeader = "end_to_end_id,amount,currency,status,booked_at"

// Result is the bank's final word on a transfer, reported to the connector's local API and
// forwarded to FacePal.
type Result struct {
	PaymentID  string `json:"payment_id"`
	EndToEndID string `json:"end_to_end_id,omitempty"`
	Status     string `json:"status"` // CREDITED or REJECTED
	ReasonCode string `json:"reason_code,omitempty"`
}
