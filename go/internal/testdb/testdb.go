// Package testdb gives Go tests a real PostgreSQL 17 carrying the schema core's Flyway builds:
// the migration files are applied as they are, so the two sides cannot drift apart.
package testdb

import (
	"context"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/testcontainers/testcontainers-go"
	"github.com/testcontainers/testcontainers-go/modules/postgres"
)

const template = "migrated"

// Server is one PostgreSQL container shared by the tests of a package.
type Server struct {
	container *postgres.PostgresContainer
	url       *url.URL
	databases atomic.Int64
}

// DB is a private, freshly migrated database.
type DB struct {
	// Admin connects as the schema owner; tests use it to set up data and to assert.
	Admin *pgxpool.Pool
	// DispatcherURL connects with only the privileges the dispatcher gets in production.
	DispatcherURL string
}

// Start runs the container and migrates the template database.
func Start(ctx context.Context) (*Server, error) {
	c, err := postgres.Run(ctx, "postgres:17",
		postgres.WithDatabase(template), postgres.WithUsername("mate"), postgres.WithPassword("mate"),
		postgres.BasicWaitStrategies())
	if err != nil {
		return nil, fmt.Errorf("start postgres: %w", err)
	}
	s := &Server{container: c}
	raw, err := c.ConnectionString(ctx, "sslmode=disable")
	if err != nil {
		return nil, err
	}
	if s.url, err = url.Parse(raw); err != nil {
		return nil, err
	}
	if err := s.migrate(ctx); err != nil {
		s.Close()
		return nil, err
	}
	return s, nil
}

// Close removes the container.
func (s *Server) Close() {
	_ = testcontainers.TerminateContainer(s.container)
}

func (s *Server) dsn(database, user, password string) string {
	u := *s.url
	u.Path = "/" + database
	u.User = url.UserPassword(user, password)
	return u.String()
}

func (s *Server) migrate(ctx context.Context) error {
	_, self, _, _ := runtime.Caller(0)
	dir := filepath.Join(filepath.Dir(self), "..", "..", "..", "core", "src", "main", "resources", "db", "migration")
	files, err := filepath.Glob(filepath.Join(dir, "V*__*.sql"))
	if err != nil || len(files) == 0 {
		return fmt.Errorf("no migrations in %s (%v)", dir, err)
	}
	version := func(path string) int {
		v, _, _ := strings.Cut(strings.TrimPrefix(filepath.Base(path), "V"), "__")
		n, _ := strconv.Atoi(v)
		return n
	}
	slices.SortFunc(files, func(a, b string) int { return version(a) - version(b) })

	pool, err := pgxpool.New(ctx, s.dsn(template, "mate", "mate"))
	if err != nil {
		return err
	}
	// A database with open connections cannot be used as a template.
	defer pool.Close()

	// Flyway creates this schema itself (spring.flyway.create-schemas).
	statements := []string{"CREATE SCHEMA core"}
	for _, f := range files {
		sql, err := os.ReadFile(f)
		if err != nil {
			return err
		}
		statements = append(statements, string(sql))
	}
	statements = append(statements, "CREATE ROLE dispatcher LOGIN PASSWORD 'dispatcher' IN ROLE webhook_dispatcher")
	for i, sql := range statements {
		if _, err := pool.Exec(ctx, sql); err != nil {
			return fmt.Errorf("migration step %d: %w", i, err)
		}
	}
	return nil
}

// New clones the migrated template into a database of its own.
func (s *Server) New(t *testing.T) *DB {
	t.Helper()
	ctx := context.Background()
	name := fmt.Sprintf("test_%d", s.databases.Add(1))

	maintenance, err := pgxpool.New(ctx, s.dsn("postgres", "mate", "mate"))
	if err != nil {
		t.Fatal(err)
	}
	defer maintenance.Close()
	if _, err := maintenance.Exec(ctx, "CREATE DATABASE "+name+" TEMPLATE "+template); err != nil {
		t.Fatal(err)
	}

	admin, err := pgxpool.New(ctx, s.dsn(name, "mate", "mate"))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(admin.Close)
	return &DB{Admin: admin, DispatcherURL: s.dsn(name, "dispatcher", "dispatcher")}
}

// Merchant inserts a merchant and returns its id.
func (db *DB) Merchant(t *testing.T) uuid.UUID {
	t.Helper()
	id := uuid.New()
	db.Exec(t, "INSERT INTO core.merchant (id, name, api_key_hash) VALUES ($1, 'm', $2)", id, id[:])
	return id
}

// Endpoint registers a webhook URL, dated an hour back so that test events are newer than it.
func (db *DB) Endpoint(t *testing.T, merchant uuid.UUID, target string) uuid.UUID {
	t.Helper()
	id := uuid.New()
	db.Exec(t, `INSERT INTO core.webhook_endpoint (id, merchant_id, url, secret, created_at)
		VALUES ($1, $2, $3, 'whsec_test', $4)`, id, merchant, target, time.Now().Add(-time.Hour))
	return id
}

// InsertEvent is the statement behind Event, for tests that need their own transaction.
const InsertEvent = `INSERT INTO core.outbox_event
	(id, merchant_id, aggregate_type, aggregate_id, event_type, payload)
	VALUES ($1, $2, 'payment', 'p1', 'payment.captured', '{"payment": {"id": "p1"}}')`

// Event commits one outbox event and returns its id.
func (db *DB) Event(t *testing.T, merchant uuid.UUID) uuid.UUID {
	t.Helper()
	id := uuid.New()
	db.Exec(t, InsertEvent, id, merchant)
	return id
}

// Exec runs a statement as the schema owner.
func (db *DB) Exec(t *testing.T, sql string, args ...any) {
	t.Helper()
	if _, err := db.Admin.Exec(context.Background(), sql, args...); err != nil {
		t.Fatal(err)
	}
}

// Count returns the single number the query selects.
func (db *DB) Count(t *testing.T, sql string, args ...any) int {
	t.Helper()
	var n int
	if err := db.Admin.QueryRow(context.Background(), sql, args...).Scan(&n); err != nil {
		t.Fatal(err)
	}
	return n
}
