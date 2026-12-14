//go:build e2e

// Package e2e drives the running Compose stack (make e2e): a payment captured through the core
// API must arrive at the demo merchant.
package e2e_test

import (
	"bytes"
	"context"
	"encoding/json"
	"io"
	"net/http"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
)

func env(name, fallback string) string {
	if v := os.Getenv(name); v != "" {
		return v
	}
	return fallback
}

var (
	core = env("CORE_URL", "http://localhost:8080")
	sink = env("SINK_URL", "http://localhost:8090")
	// How the dispatcher, inside the Compose network, reaches the sink.
	endpoint = env("SINK_ENDPOINT", "http://webhook-sink:8090/webhooks")
	database = env("DATABASE_URL", "postgres://mate:mate@localhost:5432/mate_ledger")
)

func post(t *testing.T, path, apiKey string, body any) map[string]any {
	t.Helper()
	payload, err := json.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}
	req, err := http.NewRequest(http.MethodPost, core+path, bytes.NewReader(payload))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Content-Type", "application/json")
	req.Header.Set("Idempotency-Key", uuid.NewString())
	if apiKey != "" {
		req.Header.Set("Authorization", "Bearer "+apiKey)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err != nil || resp.StatusCode/100 != 2 {
		t.Fatalf("POST %s: %d %s %v", path, resp.StatusCode, raw, err)
	}
	var out map[string]any
	if err := json.Unmarshal(raw, &out); err != nil {
		t.Fatal(err)
	}
	return out
}

func trust(t *testing.T, secret string) {
	t.Helper()
	payload, err := json.Marshal(map[string]any{"secrets": []string{secret}})
	if err != nil {
		t.Fatal(err)
	}
	req, err := http.NewRequest(http.MethodPut, sink+"/admin/secrets", bytes.NewReader(payload))
	if err != nil {
		t.Fatal(err)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusNoContent {
		t.Fatalf("setting the sink's secret: %d", resp.StatusCode)
	}
}

func TestCapturedPaymentReachesTheSink(t *testing.T) {
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()
	db, err := pgx.Connect(ctx, database)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close(ctx)

	merchant := post(t, "/v1/merchants", "", map[string]any{"name": "e2e"})
	key := merchant["api_key"].(string)
	registered := post(t, "/v1/webhook-endpoints", key, map[string]any{"url": endpoint})
	// From here on the sink answers 401 to anything not signed with this secret.
	trust(t, registered["secret"].(string))
	customer := post(t, "/v1/customers", key, map[string]any{"name": "e2e"})

	// Deposits arrive in step 15; until then the wallet is funded in the ledger directly.
	// One transaction: the ledger checks the sum at commit.
	tx, err := db.Begin(ctx)
	if err != nil {
		t.Fatal(err)
	}
	defer func() { _ = tx.Rollback(ctx) }()
	var entry int64
	if err := tx.QueryRow(ctx, `INSERT INTO core.journal_entry (entry_type, reference)
		VALUES ('TEST_SEED', $1) RETURNING id`, uuid.NewString()).Scan(&entry); err != nil {
		t.Fatal(err)
	}
	available := customer["accounts"].(map[string]any)["available"]
	if _, err := tx.Exec(ctx, `INSERT INTO core.posting (entry_id, account_id, amount, currency)
		SELECT $1::bigint, id, 1000, 'USD' FROM core.account WHERE code = 'BANK_CASH'
		UNION ALL SELECT $1::bigint, $2::bigint, -1000, 'USD'`, entry, available); err != nil {
		t.Fatal(err)
	}
	if err := tx.Commit(ctx); err != nil {
		t.Fatal(err)
	}

	payment := post(t, "/v1/payments", key,
		map[string]any{"customer_id": customer["id"], "amount": 1000, "currency": "USD"})
	id := payment["id"].(string)
	if status := post(t, "/v1/payments/"+id+"/authorize", key, map[string]any{})["status"]; status != "AUTHORIZED" {
		t.Fatalf("authorize: %v", status)
	}
	post(t, "/v1/payments/"+id+"/capture", key, map[string]any{})

	for !capturedArrived(t, id) {
		select {
		case <-ctx.Done():
			t.Fatal("payment.captured never reached the sink")
		case <-time.After(200 * time.Millisecond):
		}
	}
}

func capturedArrived(t *testing.T, payment string) bool {
	t.Helper()
	resp, err := http.Get(sink + "/admin/received")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var received []struct {
		Body   string `json:"body"`
		Status int    `json:"status"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&received); err != nil {
		t.Fatal(err)
	}
	for _, r := range received {
		if r.Status == http.StatusOK && strings.Contains(r.Body, payment) &&
			strings.Contains(r.Body, `"type":"payment.captured"`) {
			return true
		}
	}
	return false
}
