package banksim

import (
	"path/filepath"
	"testing"
)

// The same batch as the normal case, with one thing wrong in the statement. The results stay
// right: only the statement disagrees with the ledger.
func TestInjectGolden(t *testing.T) {
	for _, kind := range []string{"missing-in-bank", "missing-in-ledger", "amount-mismatch", "duplicate"} {
		t.Run(kind, func(t *testing.T) {
			dir := t.TempDir()
			results := filepath.Join(dir, "results.csv")
			statement := filepath.Join(dir, "statement.csv")
			err := Run([]string{"settle", "--batch", "testdata/normal.batch.csv", "--date", "2026-01-05",
				"--out", results, "--statement", statement, "--inject", kind})
			if err != nil {
				t.Fatal(err)
			}
			assertSameFile(t, results, "testdata/normal.results.csv")
			assertSameFile(t, statement, "testdata/inject-"+kind+".statement.csv")
		})
	}
}

func TestInjectRefusesWhatItCannotDo(t *testing.T) {
	dir := t.TempDir()
	out := []string{"--out", filepath.Join(dir, "results.csv"), "--statement", filepath.Join(dir, "statement.csv")}
	for name, args := range map[string][]string{
		"unknown kind": {"--batch", "testdata/normal.batch.csv", "--inject", "typo"},
		// Everything is returned before settlement, so there is no line to spoil.
		"empty statement": {"--batch", "testdata/r01.batch.csv", "--inject", "duplicate"},
	} {
		args = append(append([]string{"settle", "--date", "2026-01-05"}, args...), out...)
		if err := Run(args); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
}
