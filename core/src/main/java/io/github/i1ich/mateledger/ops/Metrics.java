package io.github.i1ich.mateledger.ops;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The business metrics of core, served at {@code /actuator/prometheus}. Failed webhook attempts
 * are counted by the dispatcher, where they happen.
 */
@Component
public class Metrics {

    private final MeterRegistry registry;

    Metrics(MeterRegistry registry, JdbcClient jdbc) {
        this.registry = registry;
        // Read from the database at scrape time, so they are right after a restart too.
        gauge(jdbc, "recon_breaks_open", "Reconciliation breaks nobody has closed",
                "SELECT count(*) FROM core.recon_break WHERE status = 'OPEN'");
        gauge(jdbc, "webhook_deliveries_dead", "Webhook deliveries given up on",
                "SELECT count(*) FROM webhooks.delivery WHERE status = 'DEAD'");
    }

    private void gauge(JdbcClient jdbc, String name, String description, String sql) {
        Gauge.builder(name, () -> jdbc.sql(sql).query(Long.class).single())
                .description(description)
                .register(registry);
    }

    /**
     * Counts a payment reaching a status ({@code payments_total}), once the change has committed: a
     * rolled-back transition never happened.
     */
    public void paymentReached(String status) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                registry.counter("payments", "status", status).increment();
            }
        });
    }
}
