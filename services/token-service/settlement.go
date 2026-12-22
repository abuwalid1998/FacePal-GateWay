package main

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"net/http"
	"regexp"
	"strings"
	"time"

	"github.com/abuwalid1998/facepal-gateway/libs/go/money"
)

// Card settlement (ADR-0078): each acquirer says once a day which authorisations it settled.
// The token service is the only one that speaks to acquirers and the only one that knows whose
// card paid, so it fetches the days' files and hands reconciliation the lines of one bank's
// cards: IDs, amounts and times, never anything of the card.

const (
	settlementHeader     = "authorisation_id,amount,currency,settled_at"
	bankSettlementHeader = "end_to_end_id,payment_id,amount,currency,settled_at"
	settlementMaxBytes   = 64 << 20
	settlementBatch      = 1000
	// An acquirer settles within days; one with no authorisation in this time is not asked.
	settlementLookback = 45 * 24 * time.Hour
)

var (
	errSettlementNotReady = errors.New("acquirer: the settlement file is not ready")
	errSettlementInvalid  = errors.New("acquirer: the settlement file does not follow card-acquiring-v1")
	dayRe                 = regexp.MustCompile(`^[0-9]{4}-[0-9]{2}-[0-9]{2}$`)
)

type settledLine struct{ id, amount, currency, at string }

// Settlement reads the acquirer's file for a day, in batches, checking every line.
func (a *Acquirer) Settlement(ctx context.Context, base, day string, each func([]settledLine) error) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, base+"/v1/settlements/"+day, nil)
	if err != nil {
		return err
	}
	req.Header.Set("Accept", "text/csv")
	// The client's own timeout is for one authorisation; a day's file may take longer.
	client := *a.HTTP
	client.Timeout = 2 * time.Minute
	resp, err := client.Do(req)
	if err != nil {
		return errAcquirerUnavailable
	}
	defer func() { _ = resp.Body.Close() }()
	switch resp.StatusCode {
	case http.StatusOK:
	case http.StatusNotFound:
		return errSettlementNotReady
	default:
		return errAcquirerUnavailable
	}
	body := &io.LimitedReader{R: resp.Body, N: settlementMaxBytes + 1}
	sc := bufio.NewScanner(body)
	if !sc.Scan() || strings.TrimSuffix(sc.Text(), "\r") != settlementHeader {
		return errSettlementInvalid
	}
	seen := map[string]bool{}
	batch := make([]settledLine, 0, settlementBatch)
	for sc.Scan() {
		f := strings.Split(strings.TrimSuffix(sc.Text(), "\r"), ",")
		if len(f) != 4 || !payRe.MatchString(f[0]) || seen[f[0]] {
			return errSettlementInvalid
		}
		if _, err := money.Parse(f[1], f[2]); err != nil {
			return errSettlementInvalid
		}
		at, err := time.Parse(time.RFC3339Nano, f[3])
		if err != nil {
			return errSettlementInvalid
		}
		seen[f[0]] = true
		batch = append(batch, settledLine{f[0], f[1], f[2], at.UTC().Format(time.RFC3339Nano)})
		if len(batch) == settlementBatch {
			if err := each(batch); err != nil {
				return err
			}
			batch = batch[:0]
		}
	}
	if sc.Err() != nil {
		return errAcquirerUnavailable // cut off: nothing of it counts
	}
	if body.N == 0 {
		return errSettlementInvalid // longer than the limit
	}
	if len(batch) > 0 {
		return each(batch)
	}
	return nil
}

// CardSettlement is the day's settled card payments of one bank's customers, as CSV, or nil when
// the bank's cards have paid nobody lately. Every acquirer must have answered: a part of the day
// would look like missing payments.
func (s *Service) CardSettlement(ctx context.Context, tenant, day string) ([]byte, error) {
	if !tenantRe.MatchString(tenant) || !dayRe.MatchString(day) {
		return nil, &Problem{http.StatusBadRequest, "INVALID_REQUEST", "a bank and a date"}
	}
	d, err := time.Parse(time.DateOnly, day)
	if err != nil {
		return nil, &Problem{http.StatusBadRequest, "INVALID_REQUEST", "a bank and a date"}
	}
	rows, err := s.DB.Query(ctx, `SELECT DISTINCT acquirer_tenant_id FROM instructions
		WHERE tenant_id = $1 AND acquirer_called AND created_at >= $2 ORDER BY 1`, tenant, d.Add(-settlementLookback))
	if err != nil {
		return nil, err
	}
	var acquirers []string
	for rows.Next() {
		var a string
		if err := rows.Scan(&a); err != nil {
			rows.Close()
			return nil, err
		}
		acquirers = append(acquirers, a)
	}
	rows.Close()
	if err := rows.Err(); err != nil || len(acquirers) == 0 {
		return nil, err
	}
	var out bytes.Buffer
	out.WriteString(bankSettlementHeader + "\n")
	unknown := 0
	for _, acq := range acquirers {
		base := s.AcquirerURL(acq)
		if base == "" {
			return nil, &Problem{http.StatusServiceUnavailable, "ACQUIRER_UNAVAILABLE", "an acquirer has no address any more"}
		}
		err := s.Acquirer.Settlement(ctx, base, day, func(lines []settledLine) error {
			n, err := s.ownLines(ctx, tenant, acq, lines, &out)
			unknown += n
			return err
		})
		switch {
		case errors.Is(err, errSettlementNotReady):
			return nil, &Problem{http.StatusConflict, "SETTLEMENT_NOT_READY", "an acquirer has not published this day yet"}
		case errors.Is(err, errSettlementInvalid):
			s.Log.ErrorContext(ctx, "settlement file refused", "acquirer", acq, "day", day)
			return nil, &Problem{http.StatusBadGateway, "SETTLEMENT_INVALID", "an acquirer's file does not follow card-acquiring-v1"}
		case errors.Is(err, errAcquirerUnavailable):
			return nil, &Problem{http.StatusServiceUnavailable, "ACQUIRER_UNAVAILABLE", "try again"}
		case err != nil:
			return nil, err
		}
	}
	if unknown > 0 {
		// No bank's run can show these: FacePal never sent the acquirer such a payment.
		s.Log.ErrorContext(ctx, "settlement lines FacePal never sent", "day", day, "lines", unknown)
	}
	return out.Bytes(), nil
}

// ownLines writes the lines of the bank's customers and counts those no instruction explains.
func (s *Service) ownLines(ctx context.Context, tenant, acq string, lines []settledLine, out *bytes.Buffer) (int, error) {
	ids := make([]string, len(lines))
	for i, l := range lines {
		ids[i] = l.id
	}
	rows, err := s.DB.Query(ctx, `SELECT payment_id, tenant_id, end_to_end_id FROM instructions
		WHERE payment_id = ANY($1) AND acquirer_tenant_id = $2`, ids, acq)
	if err != nil {
		return 0, err
	}
	defer rows.Close()
	type owner struct{ tenant, e2e string }
	known := map[string]owner{}
	for rows.Next() {
		var id string
		var o owner
		if err := rows.Scan(&id, &o.tenant, &o.e2e); err != nil {
			return 0, err
		}
		known[id] = o
	}
	if err := rows.Err(); err != nil {
		return 0, err
	}
	for _, l := range lines {
		if o := known[l.id]; o.tenant == tenant {
			fmt.Fprintf(out, "%s,%s,%s,%s,%s\n", o.e2e, l.id, l.amount, l.currency, l.at)
		}
	}
	return len(lines) - len(known), nil
}

func (s *Service) getCardSettlement(w http.ResponseWriter, r *http.Request) {
	csv, err := s.CardSettlement(r.Context(), r.Header.Get(tenantHeader), r.PathValue("date"))
	if err != nil {
		s.fail(w, r, err)
		return
	}
	if csv == nil {
		w.WriteHeader(http.StatusNoContent)
		return
	}
	w.Header().Set("Content-Type", "text/csv")
	w.Header().Set("Cache-Control", "no-store")
	_, _ = w.Write(csv)
}
