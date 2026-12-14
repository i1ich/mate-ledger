package dispatcher_test

import (
	"context"
	"fmt"
	"os"
	"testing"

	"github.com/jackc/pgx/v5/pgxpool"

	"github.com/i1ich/mate-ledger/go/internal/dispatcher"
	"github.com/i1ich/mate-ledger/go/internal/testdb"
)

var server *testdb.Server

func TestMain(m *testing.M) {
	var err error
	if server, err = testdb.Start(context.Background()); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	code := m.Run()
	server.Close()
	os.Exit(code)
}

// newStore returns a database of its own and a store connected to it as the dispatcher role.
func newStore(t *testing.T) (*testdb.DB, *dispatcher.Store) {
	t.Helper()
	db := server.New(t)
	pool, err := pgxpool.New(context.Background(), db.DispatcherURL)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(pool.Close)
	return db, dispatcher.NewStore(pool)
}
