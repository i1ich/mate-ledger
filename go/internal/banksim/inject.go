package banksim

import (
	"bytes"
	"encoding/csv"
	"errors"
	"fmt"
	"slices"
	"strconv"
	"time"
)

// Ways to make the statement disagree with the ledger, one per break type of reconciliation.
const (
	MissingInBank   = "missing-in-bank"
	MissingInLedger = "missing-in-ledger"
	AmountMismatch  = "amount-mismatch"
	Duplicate       = "duplicate"
)

// Columns of a statement line.
const (
	colLineID = iota
	colDate
	colReference
	colAmount
	colDescription
)

// Inject returns the statement with exactly one thing wrong on the settlement date. All but
// MissingInLedger spoil the first line of that date and fail if there is none.
func Inject(statement []byte, kind string, date time.Time) ([]byte, error) {
	rows, err := csv.NewReader(bytes.NewReader(statement)).ReadAll()
	if err != nil {
		return nil, fmt.Errorf("statement: %w", err)
	}
	day := date.Format(time.DateOnly)
	if kind == MissingInLedger {
		// A fee the platform never booked. Ids carry the date, so another day's file has its own.
		return write(append(rows, []string{"X-" + day, day, "UNKNOWN-" + day, "-25", "bank fee"}))
	}

	first := slices.IndexFunc(rows, func(row []string) bool { return row[colDate] == day })
	switch kind {
	case MissingInBank, AmountMismatch, Duplicate:
		if first < 0 {
			return nil, errors.New("inject: nothing settles on " + day)
		}
	default:
		return nil, fmt.Errorf("inject: unknown kind %q", kind)
	}

	switch kind {
	case MissingInBank:
		rows = slices.Delete(rows, first, first+1)
	case AmountMismatch:
		amount, err := strconv.ParseInt(rows[first][colAmount], 10, 64)
		if err != nil {
			return nil, fmt.Errorf("inject: %w", err)
		}
		rows[first][colAmount] = strconv.FormatInt(amount+1, 10)
	case Duplicate:
		// A new line id: core would drop a line it has seen, and a bank that books twice does not
		// reuse its id.
		again := slices.Clone(rows[first])
		again[colLineID] += "-D"
		rows = append(rows, again)
	}
	return write(rows)
}
