//go:build e2e

package e2e_test

import (
	"bytes"
	"encoding/json"
	"io"
	"math/rand/v2"
	"net/http"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/i1ich/mate-ledger/go/internal/banksim"
)

var internalKey = env("INTERNAL_KEY", "dev-internal-key")

// internal calls an /internal endpoint and returns the body of its 2xx answer.
func internal(t *testing.T, method, path, contentType string, body []byte) []byte {
	t.Helper()
	req, err := http.NewRequest(method, core+path, bytes.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	req.Header.Set("Authorization", "Bearer "+internalKey)
	if contentType != "" {
		req.Header.Set("Content-Type", contentType)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err != nil || resp.StatusCode/100 != 2 {
		t.Fatalf("%s %s: %d %s %v", method, path, resp.StatusCode, raw, err)
	}
	return raw
}

// Proof 5 of PLAN.md through the real files: each error bank-sim can inject into a statement is
// found as exactly one break of that type, and a clean day has none.
func TestEachInjectedErrorIsExactlyOneBreak(t *testing.T) {
	for kind, want := range map[string]string{
		"":                      "",
		banksim.MissingInBank:   "MISSING_IN_BANK",
		banksim.MissingInLedger: "MISSING_IN_LEDGER",
		banksim.AmountMismatch:  "AMOUNT_MISMATCH",
		banksim.Duplicate:       "DUPLICATE",
	} {
		t.Run("inject="+kind, func(t *testing.T) {
			// A day of its own, so that other runs against the same stack cannot show up in it.
			date := time.Date(2100, 1, 1, 0, 0, 0, 0, time.UTC).AddDate(0, 0, rand.IntN(1_000_000)).
				Format(time.DateOnly)
			merchant := post(t, "/v1/merchants", "", map[string]any{"name": "recon"})
			key := merchant["api_key"].(string)
			customer := post(t, "/v1/customers", key, map[string]any{"name": "recon"})
			post(t, "/v1/deposits", key, map[string]any{"customer_id": customer["id"], "amount": 100,
				"currency": "USD", "account_number": "1234567800"})

			dir := t.TempDir()
			batch := filepath.Join(dir, "batch.csv")
			results := filepath.Join(dir, "results.csv")
			statement := filepath.Join(dir, "statement.csv")
			file := internal(t, http.MethodPost, "/internal/ach/batches?date="+date, "", nil)
			if err := os.WriteFile(batch, file, 0o600); err != nil {
				t.Fatal(err)
			}
			args := []string{"settle", "--batch", batch, "--date", date, "--out", results, "--statement", statement}
			if kind != "" {
				args = append(args, "--inject", kind)
			}
			if err := banksim.Run(args); err != nil {
				t.Fatal(err)
			}
			for path, name := range map[string]string{"/internal/ach/results": results, "/internal/statements": statement} {
				content, err := os.ReadFile(name)
				if err != nil {
					t.Fatal(err)
				}
				internal(t, http.MethodPost, path, "text/csv", content)
			}

			internal(t, http.MethodPost, "/internal/recon/runs?date="+date, "", nil)
			var breaks []struct {
				Type string `json:"type"`
			}
			if err := json.Unmarshal(internal(t, http.MethodGet, "/internal/recon/breaks?date="+date, "", nil), &breaks); err != nil {
				t.Fatal(err)
			}
			switch {
			case want == "" && len(breaks) != 0:
				t.Errorf("clean day: %+v", breaks)
			case want != "" && (len(breaks) != 1 || breaks[0].Type != want):
				t.Errorf("want one %s, got %+v", want, breaks)
			}
		})
	}
}
