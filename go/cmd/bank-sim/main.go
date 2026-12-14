// Command bank-sim plays the bank: it settles or returns the items of an ACH batch file.
package main

import (
	"fmt"
	"os"

	"github.com/i1ich/mate-ledger/go/internal/banksim"
)

func main() {
	if err := banksim.Run(os.Args[1:]); err != nil {
		fmt.Fprintln(os.Stderr, "bank-sim:", err)
		os.Exit(1)
	}
}
