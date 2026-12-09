package main

import (
	"context"
	"encoding/json"
	"log/slog"
	"strings"

	"github.com/twmb/franz-go/pkg/kgo"
)

// StreamTopics are the event families the live monitor shows (contracts/events).
var StreamTopics = []string{"facepal.payment.v1", "facepal.approval.v1", "facepal.bank.v1", "facepal.iburaq.v1",
	"facepal.merchant.v1", "facepal.exception.v1", "facepal.recall_refund.v1", "facepal.fraud.v1"}

// ConsumeForStream reads the topics from their end, outside any consumer group: every replica
// needs every event for the dashboards connected to it, and a dashboard that was away catches
// up from the database, not from the stream.
func ConsumeForStream(ctx context.Context, brokers []string, hub *Hub, log *slog.Logger) error {
	cl, err := kgo.NewClient(kgo.SeedBrokers(brokers...), kgo.ConsumeTopics(StreamTopics...),
		kgo.ConsumeResetOffset(kgo.NewOffset().AtEnd()))
	if err != nil {
		return err
	}
	defer cl.Close()
	for {
		fetches := cl.PollFetches(ctx)
		if ctx.Err() != nil {
			return nil
		}
		fetches.EachError(func(topic string, _ int32, err error) {
			log.WarnContext(ctx, "kafka fetch", "topic", topic, "error", err.Error())
		})
		fetches.EachRecord(func(r *kgo.Record) {
			if e, ok := recordEvent(r); ok {
				hub.Publish(e)
			}
		})
	}
}

// recordEvent reads a record the outbox connector produced: the payload JSON as the value (a
// JSON string if a JSON converter wrapped it), id, type and tenant_id as headers.
func recordEvent(r *kgo.Record) (Event, bool) {
	h := map[string]string{}
	for _, x := range r.Headers {
		h[x.Key] = strings.Trim(string(x.Value), `"`)
	}
	data := r.Value
	var wrapped string
	if len(data) > 0 && data[0] == '"' && json.Unmarshal(data, &wrapped) == nil {
		data = []byte(wrapped)
	}
	var body struct {
		ID       string `json:"id"`
		Type     string `json:"type"`
		TenantID string `json:"tenant_id"`
	}
	if json.Unmarshal(data, &body) != nil {
		return Event{}, false
	}
	e := Event{ID: first(body.ID, h["id"]), Type: first(h["type"], body.Type), Tenant: first(h["tenant_id"], body.TenantID), Data: data}
	if e.ID == "" || e.Type == "" || !tenantID.MatchString(e.Tenant) {
		return Event{}, false
	}
	e.Type = strings.ToLower(strings.ReplaceAll(e.Type, "_", ".")) // PAYMENT_DECLINED -> payment.declined
	return e, true
}

func first(a, b string) string {
	if a != "" {
		return a
	}
	return b
}
