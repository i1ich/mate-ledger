// Package dispatcher moves outbox events to merchant endpoints.
package dispatcher

import (
	"context"
	"fmt"
	"time"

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
