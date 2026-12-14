package dispatcher

import (
	"context"
	"math"
	"net/http"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

type metrics struct {
	registry *prometheus.Registry
	failed   prometheus.Counter
}

func newMetrics(store *Store) *metrics {
	m := &metrics{
		registry: prometheus.NewRegistry(),
		failed: prometheus.NewCounter(prometheus.CounterOpts{
			Name: "webhook_deliveries_failed_total",
			Help: "Attempts to deliver a webhook that did not end in a 2xx, since this process started.",
		}),
	}
	// Asked of the database at scrape time: it is shared by every dispatcher and survives restarts.
	dead := prometheus.NewGaugeFunc(prometheus.GaugeOpts{
		Name: "webhook_deliveries_dead",
		Help: "Deliveries given up on, waiting for a replay.",
	}, func() float64 {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		n, err := store.CountDead(ctx)
		if err != nil {
			return math.NaN()
		}
		return float64(n)
	})
	m.registry.MustRegister(m.failed, dead)
	return m
}

// Metrics serves the dispatcher's metrics in the Prometheus format.
func (d *Dispatcher) Metrics() http.Handler {
	return promhttp.HandlerFor(d.metrics.registry, promhttp.HandlerOpts{})
}
