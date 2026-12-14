// Command demo walks the running Compose stack through one story (make demo): money comes in over
// the ACH-like rail, a customer pays a merchant, the merchant withdraws, and the ledger is
// reconciled against the bank statement. It fails if the balances at the end are not the expected
// ones.
package main

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"

	"github.com/i1ich/mate-ledger/go/internal/banksim"
)

// The demo's business date. Fixed, so that running it again shows the same reconciliation.
const date = "2026-01-05"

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
	sinkEndpoint = env("SINK_ENDPOINT", "http://webhook-sink:8090/webhooks")
	database     = env("DATABASE_URL", "postgres://mate:mate@localhost:5432/mate_ledger")
	internalKey  = env("INTERNAL_KEY", "dev-internal-key")
)

func main() {
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	if err := run(ctx); err != nil {
		fmt.Fprintln(os.Stderr, "demo:", err)
		os.Exit(1)
	}
}

type object = map[string]any

// demo keeps the first error; every step after it does nothing.
type demo struct {
	ctx context.Context
	key string // the merchant's API key
	err error
}

func (d *demo) call(method, url, bearer, contentType string, body []byte) []byte {
	if d.err != nil {
		return nil
	}
	req, err := http.NewRequestWithContext(d.ctx, method, url, bytes.NewReader(body))
	if err != nil {
		d.err = err
		return nil
	}
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	if contentType != "" {
		req.Header.Set("Content-Type", contentType)
	}
	if method == http.MethodPost && strings.HasPrefix(url, core+"/v1/") {
		req.Header.Set("Idempotency-Key", uuid.NewString())
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		d.err = err
		return nil
	}
	defer resp.Body.Close()
	raw, err := io.ReadAll(resp.Body)
	if err == nil && resp.StatusCode/100 != 2 {
		err = fmt.Errorf("%s %s: %d %s", method, url, resp.StatusCode, raw)
	}
	d.err = err
	return raw
}

func (d *demo) decode(raw []byte, into any) {
	if d.err == nil {
		d.err = json.Unmarshal(raw, into)
	}
}

// api is a merchant call to /v1.
func (d *demo) api(method, path string, body object) object {
	var payload []byte
	if body != nil {
		var err error
		if payload, err = json.Marshal(body); err != nil && d.err == nil {
			d.err = err
		}
	}
	out := object{}
	d.decode(d.call(method, core+path, d.key, "application/json", payload), &out)
	return out
}

func (d *demo) internal(method, path, contentType string, body []byte) []byte {
	return d.call(method, core+path, internalKey, contentType, body)
}

// bankDay builds a batch of everything submitted, lets the bank answer and loads both files.
func (d *demo) bankDay(dir, name string, extra ...string) {
	batch := filepath.Join(dir, name+".batch.csv")
	results := filepath.Join(dir, name+".results.csv")
	statement := filepath.Join(dir, name+".statement.csv")
	file := d.internal(http.MethodPost, "/internal/ach/batches?date="+date, "", nil)
	if d.err != nil {
		return
	}
	if d.err = os.WriteFile(batch, file, 0o600); d.err != nil {
		return
	}
	args := append([]string{"settle", "--batch", batch, "--date", date, "--out", results,
		"--statement", statement}, extra...)
	fmt.Printf("   bank-sim settle --date %s %s\n", date, strings.Join(extra, " "))
	if d.err = banksim.Run(args); d.err != nil {
		return
	}
	for path, source := range map[string]string{"/internal/ach/results": results, "/internal/statements": statement} {
		content, err := os.ReadFile(source)
		if err != nil {
			d.err = err
			return
		}
		d.internal(http.MethodPost, path, "text/csv", content)
	}
}

func money(minor int64) string {
	sign := ""
	if minor < 0 {
		sign, minor = "-", -minor
	}
	return fmt.Sprintf("%s%d.%02d USD", sign, minor/100, minor%100)
}

func (d *demo) balance(label string, account any, want int64) {
	got := d.api(http.MethodGet, fmt.Sprintf("/v1/accounts/%.0f/balance", account), nil)
	if d.err != nil {
		return
	}
	amount, ok := got["amount"].(float64)
	if !ok {
		d.err = fmt.Errorf("no amount in the balance of %s: %v", label, got)
		return
	}
	fmt.Printf("   %-20s %12s\n", label, money(int64(amount)))
	if int64(amount) != want {
		d.err = fmt.Errorf("%s is %s, expected %s", label, money(int64(amount)), money(want))
	}
}

func step(format string, args ...any) { fmt.Printf("\n== "+format+"\n", args...) }

func run(ctx context.Context) error {
	dir, err := os.MkdirTemp("", "mate-ledger-demo")
	if err != nil {
		return err
	}
	defer os.RemoveAll(dir)
	d := &demo{ctx: ctx}

	step("A merchant signs up, registers a webhook and creates a customer")
	merchant := d.api(http.MethodPost, "/v1/merchants", object{"name": "Demo shop"})
	d.key, _ = merchant["api_key"].(string)
	endpoint := d.api(http.MethodPost, "/v1/webhook-endpoints", object{"url": sinkEndpoint})
	// From here on the sink answers 401 to anything not signed with this secret.
	secrets, err := json.Marshal(object{"secrets": []any{endpoint["secret"]}})
	if err != nil {
		return err
	}
	d.call(http.MethodPut, sink+"/admin/secrets", "", "application/json", secrets)
	customer := d.api(http.MethodPost, "/v1/customers", object{"name": "Alice"})
	accounts, _ := customer["accounts"].(object)

	step("Alice deposits 100.00 by bank transfer, and 5.00 from an account without funds")
	for account, amount := range map[string]int{"1234567800": 10000, "1234567801": 500} {
		d.api(http.MethodPost, "/v1/deposits", object{"customer_id": customer["id"], "amount": amount,
			"currency": "USD", "account_number": account})
	}
	// The statement gets one line the ledger knows nothing about, for reconciliation to find.
	d.bankDay(dir, "deposits", "--inject", banksim.MissingInLedger)

	step("Alice pays 30.00: authorize, then capture (2%% fee)")
	payment := d.api(http.MethodPost, "/v1/payments",
		object{"customer_id": customer["id"], "amount": 3000, "currency": "USD"})
	id, _ := payment["id"].(string)
	d.api(http.MethodPost, "/v1/payments/"+id+"/authorize", object{})
	fmt.Println("   status:", d.api(http.MethodPost, "/v1/payments/"+id+"/capture", object{})["status"])

	step("The merchant withdraws 20.00")
	d.api(http.MethodPost, "/v1/payouts", object{"amount": 2000, "currency": "USD", "account_number": "9876543200"})
	d.bankDay(dir, "payout")

	step("Balances, calculated from postings")
	d.balance("Alice available", accounts["available"], 7000)
	d.balance("Alice pending", accounts["pending"], 0)
	d.balance("Alice held", accounts["held"], 0)
	d.balance("Merchant payable", merchant["payable_account_id"], 940)
	d.platformBalances()

	step("The merchant's webhook received the capture, signed")
	d.awaitWebhook(id)

	step("Reconciliation of %s", date)
	var summary struct {
		Matched    int `json:"matched"`
		OpenBreaks int `json:"open_breaks"`
	}
	d.decode(d.internal(http.MethodPost, "/internal/recon/runs?date="+date, "", nil), &summary)
	var breaks []struct {
		Type            string `json:"type"`
		Reference       string `json:"reference"`
		StatementAmount *int64 `json:"statement_amount"`
	}
	d.decode(d.internal(http.MethodGet, "/internal/recon/breaks?status=OPEN&date="+date, "", nil), &breaks)
	if d.err != nil {
		return d.err
	}
	fmt.Printf("   matched: %d, open breaks: %d\n", summary.Matched, summary.OpenBreaks)
	for _, b := range breaks {
		amount := ""
		if b.StatementAmount != nil {
			amount = money(*b.StatementAmount)
		}
		fmt.Printf("   %-18s %-22s %s\n", b.Type, b.Reference, amount)
	}
	if len(breaks) != 1 || breaks[0].Type != "MISSING_IN_LEDGER" {
		return errors.New("expected exactly the injected MISSING_IN_LEDGER break")
	}
	fmt.Println("\nDone. The one break is the statement line injected above.")
	return nil
}

func (d *demo) platformBalances() {
	if d.err != nil {
		return
	}
	db, err := pgx.Connect(d.ctx, database)
	if err != nil {
		d.err = err
		return
	}
	defer db.Close(d.ctx)
	// Platform accounts belong to no merchant, so /v1 does not show them. Shown in each account's
	// natural direction; on a stack that has been used before they include earlier runs.
	rows, err := db.Query(d.ctx, `
		SELECT a.code, (CASE WHEN a.type = 'ASSET' THEN 1 ELSE -1 END) * coalesce(sum(p.amount), 0)::bigint
		FROM core.account a LEFT JOIN core.posting p ON p.account_id = a.id
		WHERE a.owner_type = 'PLATFORM'
		GROUP BY a.id ORDER BY a.id`)
	if err != nil {
		d.err = err
		return
	}
	var code string
	var amount int64
	_, d.err = pgx.ForEachRow(rows, []any{&code, &amount}, func() error {
		fmt.Printf("   %-20s %12s\n", code, money(amount))
		return nil
	})
}

func (d *demo) awaitWebhook(payment string) {
	for d.err == nil {
		var received []struct {
			Body   string `json:"body"`
			Status int    `json:"status"`
		}
		d.decode(d.call(http.MethodGet, sink+"/admin/received", "", "", nil), &received)
		for _, r := range received {
			if r.Status == http.StatusOK && strings.Contains(r.Body, payment) &&
				strings.Contains(r.Body, `"type":"payment.captured"`) {
				fmt.Println("   payment.captured delivered")
				return
			}
		}
		select {
		case <-d.ctx.Done():
			d.err = errors.New("payment.captured never reached the sink")
		case <-time.After(200 * time.Millisecond):
		}
	}
}
