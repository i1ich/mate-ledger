// Package dispatcher moves outbox events to merchant endpoints.
package dispatcher

import (
	"context"
	"encoding/json"
	"fmt"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
)

// Store is the dispatcher's view of the database: it reads core's outbox and endpoints and owns
// the rows of webhooks.delivery.
type Store struct {
	pool *pgxpool.Pool
}

// NewStore wraps a pool connected as a member of the webhook_dispatcher role.
func NewStore(pool *pgxpool.Pool) *Store {
	return &Store{pool: pool}
}

// FanOut creates a delivery for every recent event and endpoint of its merchant that does not have
// one yet, and returns how many it created.
//
// It looks for what is missing (an anti-join) and never for "newer than the last one copied": a
// transaction that committed late would be skipped by such a cursor. The window keeps the scan
// bounded; an event left uncopied for longer than that is never delivered.
func (s *Store) FanOut(ctx context.Context, window time.Duration) (int64, error) {
	tag, err := s.pool.Exec(ctx, `
		INSERT INTO webhooks.delivery (event_id, endpoint_id)
		SELECT e.id, w.id
		FROM core.outbox_event e
		JOIN core.webhook_endpoint w
		  ON w.merchant_id = e.merchant_id AND e.created_at >= w.created_at
		WHERE e.created_at > now() - make_interval(secs => $1)
		  AND NOT EXISTS (SELECT 1 FROM webhooks.delivery d
		                  WHERE d.event_id = e.id AND d.endpoint_id = w.id)
		ON CONFLICT (event_id, endpoint_id) DO NOTHING`, window.Seconds())
	if err != nil {
		return 0, fmt.Errorf("fan out: %w", err)
	}
	return tag.RowsAffected(), nil
}

// Job is one claimed delivery with everything needed to send it.
type Job struct {
	ID uuid.UUID
	// Attempt is this claim's number. It also identifies the claim: once another dispatcher has
	// claimed the row again, results carrying an older number are ignored.
	Attempt   int
	URL       string
	EventID   uuid.UUID
	EventType string
	CreatedAt time.Time
	Payload   json.RawMessage
	// Secrets sign the request: the current one and, for a day after a rotation, the previous one.
	Secrets []string
}

// CorrelationID is the id of the request that caused the event, as core put it into the payload;
// empty if there is none.
func (j Job) CorrelationID() string {
	var payload struct {
		ID string `json:"correlation_id"`
	}
	// A payload without the field, or of another shape, simply has no id.
	_ = json.Unmarshal(j.Payload, &payload)
	return payload.ID
}

// CountDead is how many deliveries have been given up on.
func (s *Store) CountDead(ctx context.Context) (int64, error) {
	var n int64
	err := s.pool.QueryRow(ctx, `SELECT count(*) FROM webhooks.delivery WHERE status = 'DEAD'`).Scan(&n)
	if err != nil {
		return 0, fmt.Errorf("count dead: %w", err)
	}
	return n, nil
}

// Claim takes up to limit due deliveries for the length of the lease and commits, so that no
// transaction is open while they are sent. Due means pending and its time has come, or claimed
// by someone whose lease ran out with attempts to spare. SKIP LOCKED makes parallel claimers take
// different rows.
func (s *Store) Claim(ctx context.Context, limit int, lease time.Duration, maxAttempts int) ([]Job, error) {
	// One statement, so it is its own transaction. The CTE runs once, which keeps LIMIT exact.
	rows, err := s.pool.Query(ctx, `
		WITH due AS (
			SELECT id FROM webhooks.delivery
			WHERE (status = 'PENDING' AND next_attempt_at <= now())
			   OR (status = 'IN_FLIGHT' AND lease_until < now() AND attempts < $3)
			ORDER BY next_attempt_at
			LIMIT $1
			FOR UPDATE SKIP LOCKED)
		UPDATE webhooks.delivery d
		SET status = 'IN_FLIGHT', lease_until = now() + make_interval(secs => $2), attempts = d.attempts + 1
		FROM due, core.outbox_event e, core.webhook_endpoint w
		WHERE d.id = due.id AND e.id = d.event_id AND w.id = d.endpoint_id
		RETURNING d.id, d.attempts, w.url, e.id, e.event_type, e.created_at, e.payload,
			w.secret, CASE WHEN w.previous_secret_expires_at > now() THEN w.previous_secret END`,
		limit, lease.Seconds(), maxAttempts)
	if err != nil {
		return nil, fmt.Errorf("claim: %w", err)
	}
	jobs, err := pgx.CollectRows(rows, func(row pgx.CollectableRow) (Job, error) {
		var j Job
		var secret string
		var previous *string
		err := row.Scan(&j.ID, &j.Attempt, &j.URL, &j.EventID, &j.EventType, &j.CreatedAt, &j.Payload,
			&secret, &previous)
		j.Secrets = []string{secret}
		if previous != nil {
			j.Secrets = append(j.Secrets, *previous)
		}
		return j, err
	})
	if err != nil {
		return nil, fmt.Errorf("claim: %w", err)
	}
	return jobs, nil
}

// MarkDelivered records success. It returns false, changing nothing, if the claim is no longer
// the latest one.
func (s *Store) MarkDelivered(ctx context.Context, j Job) (bool, error) {
	tag, err := s.pool.Exec(ctx, `
		UPDATE webhooks.delivery
		SET status = 'DELIVERED', lease_until = NULL, last_error = NULL
		WHERE id = $1 AND status = 'IN_FLIGHT' AND attempts = $2`, j.ID, j.Attempt)
	if err != nil {
		return false, fmt.Errorf("mark delivered: %w", err)
	}
	return tag.RowsAffected() == 1, nil
}

// MarkFailed puts the delivery back to be tried again after retryIn. It returns false, changing
// nothing, if the claim is no longer the latest one.
func (s *Store) MarkFailed(ctx context.Context, j Job, reason string, retryIn time.Duration) (bool, error) {
	tag, err := s.pool.Exec(ctx, `
		UPDATE webhooks.delivery
		SET status = 'PENDING', lease_until = NULL, last_error = $3,
		    next_attempt_at = now() + make_interval(secs => $4)
		WHERE id = $1 AND status = 'IN_FLIGHT' AND attempts = $2`,
		j.ID, j.Attempt, reason, retryIn.Seconds())
	if err != nil {
		return false, fmt.Errorf("mark failed: %w", err)
	}
	return tag.RowsAffected() == 1, nil
}

// MarkDead gives up on the delivery; only Replay brings it back. It returns false, changing
// nothing, if the claim is no longer the latest one.
func (s *Store) MarkDead(ctx context.Context, j Job, reason string) (bool, error) {
	tag, err := s.pool.Exec(ctx, `
		UPDATE webhooks.delivery
		SET status = 'DEAD', lease_until = NULL, last_error = $3
		WHERE id = $1 AND status = 'IN_FLIGHT' AND attempts = $2`, j.ID, j.Attempt, reason)
	if err != nil {
		return false, fmt.Errorf("mark dead: %w", err)
	}
	return tag.RowsAffected() == 1, nil
}

// Bury gives up on deliveries whose last attempt was claimed and never recorded, typically because
// the dispatcher died. Claim leaves them alone, so without this they would stay IN_FLIGHT.
func (s *Store) Bury(ctx context.Context, maxAttempts int) (int64, error) {
	tag, err := s.pool.Exec(ctx, `
		UPDATE webhooks.delivery
		SET status = 'DEAD', lease_until = NULL, last_error = 'lease expired on the last attempt'
		WHERE status = 'IN_FLIGHT' AND lease_until < now() AND attempts >= $1`, maxAttempts)
	if err != nil {
		return 0, fmt.Errorf("bury: %w", err)
	}
	return tag.RowsAffected(), nil
}

// Replay makes a DEAD delivery due again with all its attempts. It returns false if there is no
// dead delivery with that id.
func (s *Store) Replay(ctx context.Context, id uuid.UUID) (bool, error) {
	tag, err := s.pool.Exec(ctx, `
		UPDATE webhooks.delivery
		SET status = 'PENDING', attempts = 0, next_attempt_at = now(), last_error = NULL
		WHERE id = $1 AND status = 'DEAD'`, id)
	if err != nil {
		return false, fmt.Errorf("replay: %w", err)
	}
	return tag.RowsAffected() == 1, nil
}
