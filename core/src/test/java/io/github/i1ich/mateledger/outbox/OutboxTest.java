package io.github.i1ich.mateledger.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.i1ich.mateledger.payments.PaymentsTestBase;
import io.github.i1ich.mateledger.support.ApiClient.Response;
import io.github.i1ich.mateledger.support.Concurrently;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class OutboxTest extends PaymentsTestBase {

    private final JsonMapper json = JsonMapper.builder().build();

    private record Event(String aggregateType, String eventType, JsonNode payload) {
    }

    private List<Event> events(String paymentId) {
        return jdbc.sql("""
                SELECT aggregate_type, event_type, payload::text FROM core.outbox_event
                WHERE aggregate_id = ? ORDER BY created_at, event_type
                """).param(paymentId)
                .query((rs, i) -> new Event(rs.getString(1), rs.getString(2), json.readTree(rs.getString(3))))
                .list();
    }

    private List<String> eventTypes(String paymentId) {
        return events(paymentId).stream().map(Event::eventType).toList();
    }

    @Test
    void creatingAPaymentWritesOnePaymentCreatedEvent() {
        Response created = createPayment(500);

        List<Event> events = events(created.str("id"));

        assertThat(events).hasSize(1);
        Event e = events.get(0);
        assertThat(e.aggregateType()).isEqualTo("payment");
        assertThat(e.eventType()).isEqualTo("payment.created");
        assertThat(e.payload().at("/payment/id").asString()).isEqualTo(created.str("id"));
        assertThat(e.payload().at("/payment/status").asString()).isEqualTo("CREATED");
        assertThat(e.payload().at("/payment/amount").asLong()).isEqualTo(500);
        assertThat(e.payload().at("/payment/currency").asString()).isEqualTo("USD");
        assertThat(e.payload().at("/payment/merchant_id").asString()).isEqualTo(merchantId);
        assertThat(jdbc.sql("SELECT merchant_id::text FROM core.outbox_event WHERE aggregate_id = ?")
                .param(created.str("id")).query(String.class).single())
                .as("the column the dispatcher routes by").isEqualTo(merchantId);
    }

    @Test
    void everyTransitionWritesExactlyOneEventWithTheRightTypeAndPayload() {
        String id = authorizedPayment(1_000, 400);
        Response captured = action(id, "capture", 300L);
        creditMerchant(100); // the 2% fee is kept by the platform; the merchant needs funds to refund it
        action(id, "refund", 100L);
        Response refunded = action(id, "refund");

        assertThat(captured.str("status")).isEqualTo("CAPTURED");
        assertThat(refunded.str("status")).isEqualTo("REFUNDED");
        List<Event> events = events(id);
        assertThat(events.stream().map(Event::eventType)).containsExactlyInAnyOrder(
                "payment.created", "payment.authorized", "payment.captured", "payment.refunded", "payment.refunded");

        Event capture = events.stream().filter(e -> e.eventType().equals("payment.captured")).findFirst().orElseThrow();
        assertThat(capture.payload().at("/payment/status").asString()).isEqualTo("CAPTURED");
        assertThat(capture.payload().at("/payment/captured_amount").asLong()).isEqualTo(300);
        assertThat(capture.payload().at("/payment/fee_amount").asLong()).isEqualTo(6);

        List<Event> refunds = events.stream().filter(e -> e.eventType().equals("payment.refunded")).toList();
        assertThat(refunds.stream().map(e -> e.payload().at("/refund/amount").asLong()))
                .containsExactlyInAnyOrder(100L, 200L);
        assertThat(refunds.stream().map(e -> e.payload().at("/payment/status").asString()))
                .containsExactlyInAnyOrder("PARTIALLY_REFUNDED", "REFUNDED");
        refunds.forEach(e -> assertThat(e.payload().at("/refund/id").asString()).isNotBlank());
    }

    @Test
    void voidWritesAVoidedEvent() {
        String id = authorizedPayment(1_000, 400);

        action(id, "void");

        assertThat(eventTypes(id)).containsExactlyInAnyOrder("payment.created", "payment.authorized", "payment.voided");
    }

    @Test
    void aDeclineIsAStateChangeAndWritesADeclinedEvent() {
        String id = createPayment(500).str("id");

        action(id, "authorize");

        List<Event> events = events(id);
        assertThat(events.stream().map(Event::eventType))
                .containsExactlyInAnyOrder("payment.created", "payment.declined");
        Event declined = events.stream().filter(e -> e.eventType().equals("payment.declined")).findFirst().orElseThrow();
        assertThat(declined.payload().at("/payment/decline_code").asString()).isEqualTo("insufficient_funds");
    }

    @Test
    void aRejectedTransitionWritesNoEvent() {
        String id = createPayment(500).str("id");

        Response r = action(id, "capture"); // CREATED -> CAPTURED is not allowed

        assertThat(r.status()).isEqualTo(409);
        assertThat(eventTypes(id)).containsExactly("payment.created");
    }

    @Test
    void aRolledBackTransitionWritesNoEvent() {
        seedWallet(1_000);
        String id = createPayment(300).str("id");
        String key = UUID.randomUUID().toString();
        // Deferred, so it fires at COMMIT, after the event row and the postings were written.
        jdbc.sql("""
                CREATE FUNCTION core.test_fail_at_commit() RETURNS trigger LANGUAGE plpgsql AS
                $$ BEGIN RAISE EXCEPTION 'injected failure at commit'; END $$
                """).update();
        jdbc.sql("""
                CREATE CONSTRAINT TRIGGER test_fail_at_commit AFTER INSERT ON core.outbox_event
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
                WHEN (NEW.event_type = 'payment.authorized') EXECUTE FUNCTION core.test_fail_at_commit()
                """).update();
        Response failed;
        try {
            failed = api.post("/v1/payments/" + id + "/authorize", apiKey, key, Map.of());
        } finally {
            jdbc.sql("DROP TRIGGER test_fail_at_commit ON core.outbox_event").update();
            jdbc.sql("DROP FUNCTION core.test_fail_at_commit()").update();
        }

        assertThat(failed.status()).isEqualTo(500);
        assertThat(eventTypes(id)).containsExactly("payment.created");
        assertThat(entryTypesFor(id)).isEmpty();
        assertThat(action(id, "void").status()).as("still CREATED, so void is illegal").isEqualTo(409);

        Response retry = api.post("/v1/payments/" + id + "/authorize", apiKey, key, Map.of());

        assertThat(retry.str("status")).isEqualTo("AUTHORIZED");
        assertThat(eventTypes(id)).containsExactlyInAnyOrder("payment.created", "payment.authorized");
    }

    @Test
    void tenParallelRequestsWithOneKeyCreateOnePaymentAndOneEvent() throws Exception {
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("customer_id", customerId, "amount", 700, "currency", "USD");
        List<Callable<Response>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> api.post("/v1/payments", apiKey, key, body));
        }

        List<Response> responses = Concurrently.run(tasks);

        assertThat(responses).allSatisfy(r -> {
            assertThat(r.status()).isEqualTo(201);
            assertThat(r.str("id")).isEqualTo(responses.get(0).str("id"));
        });
        assertThat(jdbc.sql("SELECT count(*) FROM core.payment WHERE merchant_id = ?::uuid")
                .param(merchantId).query(Long.class).single()).isEqualTo(1);
        assertThat(eventTypes(responses.get(0).str("id"))).containsExactly("payment.created");
    }

    @Test
    void eventsCannotBeWrittenOutsideATransaction(@org.springframework.beans.factory.annotation.Autowired Outbox outbox) {
        org.junit.jupiter.api.Assertions.assertThrows(Exception.class,
                () -> outbox.publish(UUID.fromString(merchantId), "payment", "x", "payment.created", Map.of()));
    }
}
