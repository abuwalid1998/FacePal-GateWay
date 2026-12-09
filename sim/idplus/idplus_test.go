package idplus

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/abuwalid1998/facepal-gateway/sim/seed"
)

func TestVerifications(t *testing.T) {
	s := New()
	d, err := seed.Load("../..")
	if err != nil || s.Load(d) != nil {
		t.Fatal(err)
	}
	srv := httptest.NewServer(s.Routes())
	defer srv.Close()
	c := d.Customers[0]
	cases := []struct {
		name, id, fullName, scenario string
		status                       int
		result                       string
	}{
		{"known person", c.NationalID, c.Name, "", 200, "VERIFIED"},
		{"wrong name", c.NationalID, "Someone Else", "", 200, "NOT_VERIFIED"},
		{"unknown ID", "999999999", c.Name, "", 200, "NOT_VERIFIED"},
		{"no-match scenario", c.NationalID, c.Name, "no-match", 200, "NOT_VERIFIED"},
		{"suspended identity", c.NationalID, c.Name, "suspended", 200, "SUSPENDED"},
		{"iDplus down", c.NationalID, c.Name, "unavailable", 503, ""},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			body, _ := json.Marshal(map[string]string{"national_id": tc.id, "full_name": tc.fullName})
			req, _ := http.NewRequest("POST", srv.URL+"/v1/identity-verifications", bytes.NewReader(body))
			req.Header.Set("Idempotency-Key", "k-"+tc.name)
			if tc.scenario != "" {
				req.Header.Set("X-Sim-Scenario", tc.scenario)
			}
			resp, err := http.DefaultClient.Do(req)
			if err != nil || resp.StatusCode != tc.status {
				t.Fatalf("%v %d", err, resp.StatusCode)
			}
			var v Verification
			_ = json.NewDecoder(resp.Body).Decode(&v)
			if v.Result != tc.result {
				t.Fatalf("result %q", v.Result)
			}
		})
	}
}
