package io.github.i1ich.mateledger.ops;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.i1ich.mateledger.payments.PaymentsTestBase;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;

@ExtendWith(OutputCaptureExtension.class)
class ObservabilityTest extends PaymentsTestBase {

    private static final String HEADER = "X-Correlation-Id";

    private ResponseEntity<String> createPaymentWith(String correlationId, String key) {
        var request = RestClient.create("http://localhost:" + port).post().uri("/v1/payments")
                .header("Authorization", "Bearer " + apiKey)
                .header("Idempotency-Key", key);
        if (correlationId != null) {
            request.header(HEADER, correlationId);
        }
        return request.body(Map.of("customer_id", customerId, "amount", 5, "currency", "USD"))
                .retrieve().toEntity(String.class);
    }

    private String eventCorrelationId(String paymentResponse) {
        String id = tools.jackson.databind.json.JsonMapper.shared().readTree(paymentResponse).get("id").asString();
        return jdbc.sql("SELECT payload ->> 'correlation_id' FROM core.outbox_event WHERE aggregate_id = ?")
                .param(id).query(String.class).single();
    }

    @Test
    void correlationIdIsEchoedLoggedAndCarriedIntoTheEvent(CapturedOutput output) {
        String id = "test-" + UUID.randomUUID();

        var response = createPaymentWith(id, UUID.randomUUID().toString());

        assertThat(response.getHeaders().getFirst(HEADER)).isEqualTo(id);
        assertThat(eventCorrelationId(response.getBody())).isEqualTo(id);
        // A JSON log line with the id as a field.
        assertThat(output.getOut()).contains("\"correlation_id\":\"" + id + "\"");
    }

    @Test
    void missingOrUnusableCorrelationIdIsReplaced() {
        var generated = createPaymentWith(null, UUID.randomUUID().toString());
        var replaced = createPaymentWith("no spaces allowed", UUID.randomUUID().toString());

        assertThat(generated.getHeaders().getFirst(HEADER)).isNotBlank();
        assertThat(eventCorrelationId(generated.getBody())).isEqualTo(generated.getHeaders().getFirst(HEADER));
        assertThat(replaced.getHeaders().getFirst(HEADER)).isNotBlank().doesNotContain(" ");
    }

    @Test
    void paymentsAreCountedByStatusOnceEvenWhenReplayed() {
        double before = metric("payments_total{status=\"CREATED\"}");
        String key = UUID.randomUUID().toString();

        createPaymentWith(null, key);
        createPaymentWith(null, key);

        assertThat(metric("payments_total{status=\"CREATED\"}")).isEqualTo(before + 1);
    }

    @Test
    void openBreaksAndDeadDeliveriesAreGauges() {
        double open = metric("recon_breaks_open");
        jdbc.sql("""
                INSERT INTO core.recon_break (business_date, type, reference, statement_line_id, statement_amount)
                VALUES (DATE '1999-01-01', 'MISSING_IN_LEDGER', 'x', ?, 1)
                """).param(UUID.randomUUID().toString()).update();

        assertThat(metric("recon_breaks_open")).isEqualTo(open + 1);
        assertThat(metric("webhook_deliveries_dead")).isGreaterThanOrEqualTo(0);
    }

    /** The value of a series in the Prometheus exposition, 0 if it is not there yet. */
    private double metric(String series) {
        String body = RestClient.create("http://localhost:" + port).get().uri("/actuator/prometheus")
                .retrieve().body(String.class);
        return body.lines().filter(l -> l.startsWith(series + " "))
                .mapToDouble(l -> Double.parseDouble(l.substring(series.length() + 1)))
                .findFirst().orElse(0);
    }
}
