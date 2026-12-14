package io.github.i1ich.mateledger.outbox;

import io.github.i1ich.mateledger.web.CorrelationIdFilter;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

/**
 * The only way to write an {@code outbox_event} row. It must be called inside the transaction that
 * makes the state change: with no open transaction it fails instead of writing an event that could
 * outlive a rolled-back change (or describe a change that never committed).
 */
@Component
public class Outbox {

    private final JdbcClient jdbc;
    private final JsonMapper json;

    Outbox(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void publish(UUID merchantId, String aggregateType, String aggregateId, String eventType, Object payload) {
        jdbc.sql("""
                INSERT INTO core.outbox_event (merchant_id, aggregate_type, aggregate_id, event_type, payload)
                VALUES (?, ?, ?, ?, CAST(? AS jsonb)
                    || jsonb_strip_nulls(jsonb_build_object('correlation_id', CAST(? AS text))))
                """)
                .params(merchantId, aggregateType, aggregateId, eventType, json.writeValueAsString(payload),
                        MDC.get(CorrelationIdFilter.MDC_KEY))
                .update();
    }
}
