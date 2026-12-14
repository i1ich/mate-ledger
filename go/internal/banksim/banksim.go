// Package banksim plays the bank side of the ACH-like rail: it reads a batch file and answers
// with a results file and a bank statement. The same input always gives the same output.
package banksim

import (
	"bytes"
	"encoding/csv"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"slices"
	"strconv"
	"strings"
	"time"
)

const header = "line_id,type,reference,account_number,amount,currency\n"

const (
	debit  = "DEBIT"  // a deposit: money comes into the platform's bank account
	credit = "CREDIT" // a payout: money leaves it
)

type item struct {
	lineID, kind, reference, account, currency string
	amount                                     int64
}

// The end of the account number decides what the bank does with an item.
//
//	01  returned R01 (insufficient funds) instead of settling
//	03  returned R03 (no account) instead of settling
//	91  settles, then returned R01 on the return date
//	    anything else settles
func earlyReturnCode(account string) string {
	switch {
	case strings.HasSuffix(account, "01"):
		return "R01"
	case strings.HasSuffix(account, "03"):
		return "R03"
	default:
		return ""
	}
}

func returnsLate(account string) bool { return strings.HasSuffix(account, "91") }

// Settle answers a batch. date is when items settle or are returned at once; returnDate, which
// must be later, is when the late returns arrive.
func Settle(batch io.Reader, date, returnDate time.Time) (results, statement []byte, err error) {
	if !returnDate.After(date) {
		return nil, nil, errors.New("the return date must be after the settlement date")
	}
	items, err := read(batch)
	if err != nil {
		return nil, nil, err
	}

	res := [][]string{{"line_id", "reference", "type", "outcome", "return_code", "date", "amount", "currency"}}
	stm := [][]string{{"line_id", "date", "reference", "amount", "description"}}
	result := func(it item, suffix, outcome, code string, on time.Time) {
		res = append(res, []string{it.lineID + suffix, it.reference, it.kind, outcome, code,
			on.Format(time.DateOnly), strconv.FormatInt(it.amount, 10), it.currency})
	}
	// Statement amounts are signed as the platform's bank account sees them.
	line := func(it item, suffix, description string, amount int64, on time.Time) {
		stm = append(stm, []string{it.lineID + suffix, on.Format(time.DateOnly), it.reference,
			strconv.FormatInt(amount, 10), "ACH " + strings.ToLower(it.kind) + " " + description})
	}
	signed := func(it item) int64 {
		if it.kind == credit {
			return -it.amount
		}
		return it.amount
	}

	for _, it := range items {
		if code := earlyReturnCode(it.account); code != "" {
			result(it, "-R", "RETURNED", code, date)
			continue
		}
		result(it, "-S", "SETTLED", "", date)
		line(it, "-S", "settled", signed(it), date)
	}
	for _, it := range items {
		if returnsLate(it.account) {
			result(it, "-R", "RETURNED", "R01", returnDate)
			line(it, "-R", "returned R01", -signed(it), returnDate)
		}
	}

	if results, err = write(res); err != nil {
		return nil, nil, err
	}
	if statement, err = write(stm); err != nil {
		return nil, nil, err
	}
	return results, statement, nil
}

func read(batch io.Reader) ([]item, error) {
	rows, err := csv.NewReader(batch).ReadAll()
	if err != nil {
		return nil, fmt.Errorf("batch: %w", err)
	}
	if len(rows) == 0 || !slices.Equal(rows[0], strings.Split(strings.TrimSpace(header), ",")) {
		return nil, fmt.Errorf("batch: the first line must be %q", strings.TrimSpace(header))
	}
	seen := map[string]bool{}
	items := make([]item, 0, len(rows)-1)
	for i, row := range rows[1:] {
		amount, err := strconv.ParseInt(row[4], 10, 64)
		it := item{lineID: row[0], kind: row[1], reference: row[2], account: row[3], amount: amount, currency: row[5]}
		switch {
		case err != nil || amount <= 0:
			err = fmt.Errorf("amount %q is not a positive whole number of minor units", row[4])
		case it.kind != debit && it.kind != credit:
			err = fmt.Errorf("unknown type %q", it.kind)
		case it.lineID == "" || it.reference == "":
			err = errors.New("line_id and reference are required")
		case seen[it.lineID]:
			err = fmt.Errorf("line_id %q appears twice", it.lineID)
		}
		if err != nil {
			return nil, fmt.Errorf("batch line %d: %w", i+2, err)
		}
		seen[it.lineID] = true
		items = append(items, it)
	}
	return items, nil
}

func write(rows [][]string) ([]byte, error) {
	var out bytes.Buffer
	if err := csv.NewWriter(&out).WriteAll(rows); err != nil {
		return nil, err
	}
	return out.Bytes(), nil
}

const usage = "usage: bank-sim settle --batch in.csv --date 2026-01-05 --out results.csv " +
	"--statement statement.csv [--return-date 2026-01-07] " +
	"[--inject missing-in-bank|missing-in-ledger|amount-mismatch|duplicate]"

// Run executes the command line, without the program name.
func Run(args []string) error {
	if len(args) == 0 || args[0] != "settle" {
		return errors.New(usage)
	}
	flags := flag.NewFlagSet("settle", flag.ContinueOnError)
	batch := flags.String("batch", "", "batch file from core")
	day := flags.String("date", "", "settlement date, YYYY-MM-DD")
	returnDay := flags.String("return-date", "", "date of the late returns (default: two days after --date)")
	out := flags.String("out", "", "results file to write")
	statement := flags.String("statement", "", "bank statement to write")
	inject := flags.String("inject", "", "break the statement in one way, to try out reconciliation")
	if err := flags.Parse(args[1:]); err != nil {
		return err
	}
	if *batch == "" || *day == "" || *out == "" || *statement == "" || flags.NArg() > 0 {
		return errors.New(usage)
	}
	date, err := time.Parse(time.DateOnly, *day)
	if err != nil {
		return fmt.Errorf("--date: %w", err)
	}
	returnDate := date.AddDate(0, 0, 2)
	if *returnDay != "" {
		if returnDate, err = time.Parse(time.DateOnly, *returnDay); err != nil {
			return fmt.Errorf("--return-date: %w", err)
		}
	}

	in, err := os.Open(*batch)
	if err != nil {
		return err
	}
	defer in.Close()
	results, bankStatement, err := Settle(in, date, returnDate)
	if err != nil {
		return err
	}
	if *inject != "" {
		if bankStatement, err = Inject(bankStatement, *inject, date); err != nil {
			return err
		}
	}
	if err := os.WriteFile(*out, results, 0o644); err != nil {
		return err
	}
	return os.WriteFile(*statement, bankStatement, 0o644)
}
