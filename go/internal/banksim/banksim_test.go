package banksim

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// Golden files: testdata/<name>.batch.csv in, <name>.results.csv and <name>.statement.csv out.
func TestSettleGolden(t *testing.T) {
	for _, name := range []string{"normal", "r01", "r03", "late"} {
		t.Run(name, func(t *testing.T) {
			dir := t.TempDir()
			results := filepath.Join(dir, "results.csv")
			statement := filepath.Join(dir, "statement.csv")
			err := Run([]string{"settle", "--batch", "testdata/" + name + ".batch.csv", "--date", "2026-01-05",
				"--return-date", "2026-01-08", "--out", results, "--statement", statement})
			if err != nil {
				t.Fatal(err)
			}
			assertSameFile(t, results, "testdata/"+name+".results.csv")
			assertSameFile(t, statement, "testdata/"+name+".statement.csv")
		})
	}
}

func assertSameFile(t *testing.T, got, want string) {
	t.Helper()
	g, err := os.ReadFile(got)
	if err != nil {
		t.Fatal(err)
	}
	w, err := os.ReadFile(want)
	if err != nil {
		t.Fatal(err)
	}
	// A Windows checkout may give the golden files CRLF; the output is always LF.
	if string(g) != strings.ReplaceAll(string(w), "\r\n", "\n") {
		t.Errorf("%s:\n%s\nwant:\n%s", want, g, w)
	}
}

func TestLateReturnDefaultsToTwoDaysLater(t *testing.T) {
	results, _, err := Settle(strings.NewReader(header+"1,DEBIT,ref,123491,5,USD\n"),
		date(t, "2026-01-31"), date(t, "2026-02-02"))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(results), "1-R,ref,DEBIT,RETURNED,R01,2026-02-02,5,USD") {
		t.Errorf("got:\n%s", results)
	}
	dir := t.TempDir()
	batch := filepath.Join(dir, "batch.csv")
	if err := os.WriteFile(batch, []byte(header+"1,DEBIT,ref,123491,5,USD\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	out := filepath.Join(dir, "results.csv")
	err = Run([]string{"settle", "--batch", batch, "--date", "2026-01-31", "--out", out,
		"--statement", filepath.Join(dir, "statement.csv")})
	if err != nil {
		t.Fatal(err)
	}
	got, err := os.ReadFile(out)
	if err != nil {
		t.Fatal(err)
	}
	if string(got) != string(results) {
		t.Errorf("got:\n%s\nwant:\n%s", got, results)
	}
}

func TestBadInputIsRefused(t *testing.T) {
	for name, batch := range map[string]string{
		"wrong header":    "a,b\n",
		"unknown type":    header + "1,OTHER,ref,1234,5,USD\n",
		"zero amount":     header + "1,DEBIT,ref,1234,0,USD\n",
		"decimal amount":  header + "1,DEBIT,ref,1234,5.00,USD\n",
		"missing column":  header + "1,DEBIT,ref,1234,5\n",
		"repeated line":   header + "1,DEBIT,a,1234,5,USD\n1,DEBIT,b,1234,5,USD\n",
		"empty reference": header + "1,DEBIT,,1234,5,USD\n",
	} {
		if _, _, err := Settle(strings.NewReader(batch), date(t, "2026-01-05"), date(t, "2026-01-07")); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
	if _, _, err := Settle(strings.NewReader(header), date(t, "2026-01-05"), date(t, "2026-01-05")); err == nil {
		t.Error("return date on the settlement date: accepted")
	}
}

func date(t *testing.T, s string) time.Time {
	t.Helper()
	d, err := time.Parse(time.DateOnly, s)
	if err != nil {
		t.Fatal(err)
	}
	return d
}
