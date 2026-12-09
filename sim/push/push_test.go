package push

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/rsa"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	fpcrypto "github.com/abuwalid1998/facepal-gateway/services/notifications/crypto"
)

func TestFCMAndAPNsReachTheInbox(t *testing.T) {
	rk, _ := rsa.GenerateKey(rand.Reader, 2048)
	ek, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	s := New(&rk.PublicKey, &ek.PublicKey, "facepal-sandbox", "ps.sandbox.bankapp")
	fcm := httptest.NewServer(s.Routes())
	defer fcm.Close()
	apns := httptest.NewUnstartedServer(s.APNsRoutes())
	apns.EnableHTTP2 = true
	apns.StartTLS()
	defer apns.Close()

	now := time.Now()
	assertion, _ := fpcrypto.SignRS256(rk, "k1", map[string]any{"iss": "push@sandbox", "aud": fcm.URL + "/token",
		"scope": "https://www.googleapis.com/auth/firebase.messaging", "iat": now.Unix(), "exp": now.Add(time.Hour).Unix()})
	resp, err := http.PostForm(fcm.URL+"/token", url.Values{"grant_type": {"urn:ietf:params:oauth:grant-type:jwt-bearer"}, "assertion": {assertion}})
	if err != nil || resp.StatusCode != 200 {
		t.Fatalf("token: %v %v", resp.StatusCode, err)
	}
	var at struct {
		AccessToken string `json:"access_token"`
	}
	_ = json.NewDecoder(resp.Body).Decode(&at)
	_ = resp.Body.Close()

	send := func(body string) int {
		req, _ := http.NewRequest("POST", fcm.URL+"/v1/projects/facepal-sandbox/messages:send", strings.NewReader(body))
		req.Header.Set("Authorization", "Bearer "+at.AccessToken)
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		_ = resp.Body.Close()
		return resp.StatusCode
	}
	ok := `{"message":{"token":"fcm-tok","notification":{"body":"Corner Grocery"},"data":{"request_id":"rq_1"},"android":{"priority":"high"}}}`
	if c := send(ok); c != 200 {
		t.Fatalf("send: %d", c)
	}
	if c := send(`{"message":{"token":"fcm-tok","notification":{"body":"x"},"data":{"request_id":"rq_1","amount":"87.50"}}}`); c != 400 {
		t.Fatalf("an amount got through: %d", c)
	}

	jwt, _ := fpcrypto.SignES256(ek, "KEY", map[string]any{"iss": "TEAM", "iat": now.Unix()})
	req, _ := http.NewRequest("POST", apns.URL+"/3/device/apns-tok", strings.NewReader(`{"aps":{"alert":{"body":"Corner Grocery"},"sound":"default"},"request_id":"rq_2"}`))
	req.Header.Set("authorization", "bearer "+jwt)
	req.Header.Set("apns-topic", "ps.sandbox.bankapp")
	req.Header.Set("apns-push-type", "alert")
	resp, err = apns.Client().Do(req)
	if err != nil || resp.StatusCode != 200 || resp.ProtoMajor != 2 {
		t.Fatalf("apns: %v %v", resp, err)
	}
	_ = resp.Body.Close()

	for token, want := range map[string]string{"fcm-tok": "rq_1", "apns-tok": "rq_2"} {
		resp, _ := http.Get(fcm.URL + "/admin/inbox/" + token + "?wait=1")
		var got []Received
		_ = json.NewDecoder(resp.Body).Decode(&got)
		_ = resp.Body.Close()
		if len(got) != 1 || got[0].RequestID != want || got[0].Display != "Corner Grocery" {
			t.Fatalf("%s inbox %+v", token, got)
		}
	}
	start := time.Now()
	resp, _ = http.Get(fcm.URL + "/admin/inbox/nobody?wait=1")
	_ = resp.Body.Close()
	if time.Since(start) < 900*time.Millisecond {
		t.Fatal("an empty inbox did not wait")
	}
}
