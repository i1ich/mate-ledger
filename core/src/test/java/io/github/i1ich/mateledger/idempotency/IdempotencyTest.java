package io.github.i1ich.mateledger.idempotency;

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

/** One test per row of the idempotency table in PLAN.md section 6. */
class IdempotencyTest extends PaymentsTestBase {

    private Map<String, Object> paymentBody(long amount) {
        return Map.of("customer_id", customerId, "amount", amount, "currency", "USD");
    }

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    @Test
    void noKeyIs400() {
        Response r = api.post("/v1/payments", apiKey, null, paymentBody(100));

        assertThat(r.status()).isEqualTo(400);
        assertThat(r.code()).isEqualTo("missing_idempotency_key");
        assertThat(count("SELECT count(*) FROM core.payment WHERE merchant_id = '" + merchantId + "'")).isZero();
    }

    @Test
    void noKeyIs400ForEveryWriteIncludingSignUp() {
        assertThat(api.post("/v1/customers", apiKey, null, Map.of("name", "Bob")).code())
                .isEqualTo("missing_idempotency_key");
        assertThat(api.post("/v1/merchants", null, null, Map.of("name", "Shop")).code())
                .isEqualTo("missing_idempotency_key");
        assertThat(api.post("/v1/payments/" + UUID.randomUUID() + "/authorize", apiKey, null, Map.of()).code())
                .isEqualTo("missing_idempotency_key");
    }

    @Test
    void authIsCheckedBeforeTheKey() {
        Response r = api.post("/v1/payments", null, null, paymentBody(100));
        assertThat(r.status()).isEqualTo(401);
    }

    @Test
    void newKeyIsProcessedAndTheResponseIsStored() {
        String key = UUID.randomUUID().toString();

        Response r = api.post("/v1/payments", apiKey, key, paymentBody(100));

        assertThat(r.status()).isEqualTo(201);
        var stored = jdbc.sql("""
                SELECT response_status, response_body->>'id' FROM core.idempotency_key
                WHERE merchant_id = :m::uuid AND key = :k
                """).param("m", merchantId).param("k", key)
                .query((rs, i) -> rs.getInt(1) + " " + rs.getString(2)).single();
        assertThat(stored).isEqualTo("201 " + r.str("id"));
    }

    @Test
    void sameKeySameBodyReturnsTheStoredResponseWithoutNewPostings() {
        seedWallet(1_000);
        String paymentId = createPayment(300).str("id");
        String key = UUID.randomUUID().toString();

        Response first = api.post("/v1/payments/" + paymentId + "/authorize", apiKey, key, Map.of());
        long entries = count("SELECT count(*) FROM core.journal_entry");
        long postings = count("SELECT count(*) FROM core.posting");
        Response second = api.post("/v1/payments/" + paymentId + "/authorize", apiKey, key, Map.of());

        assertThat(first.str("status")).isEqualTo("AUTHORIZED");
        assertThat(second.status()).isEqualTo(first.status());
        assertThat(second.body()).isEqualTo(first.body());
        assertThat(count("SELECT count(*) FROM core.journal_entry")).isEqualTo(entries);
        assertThat(count("SELECT count(*) FROM core.posting")).isEqualTo(postings);
        assertThat(balance(held)).isEqualTo(300);
    }

    @Test
    void replayedCreateReturnsTheSamePaymentAndCreatesNoSecondOne() {
        String key = UUID.randomUUID().toString();

        Response first = api.post("/v1/payments", apiKey, key, paymentBody(100));
        Response second = api.post("/v1/payments", apiKey, key, paymentBody(100));

        assertThat(second.status()).isEqualTo(201);
        assertThat(second.str("id")).isEqualTo(first.str("id"));
        assertThat(count("SELECT count(*) FROM core.payment WHERE merchant_id = '" + merchantId + "'")).isEqualTo(1);
    }

    @Test
    void jsonKeyOrderAndWhitespaceDoNotChangeTheBodyHash() {
        String key = UUID.randomUUID().toString();
        Map<String, Object> reordered = new java.util.LinkedHashMap<>();
        reordered.put("currency", "USD");
        reordered.put("amount", 100);
        reordered.put("customer_id", customerId);

        Response first = api.post("/v1/payments", apiKey, key, paymentBody(100));
        Response second = api.post("/v1/payments", apiKey, key, reordered);

        assertThat(second.status()).isEqualTo(201);
        assertThat(second.str("id")).isEqualTo(first.str("id"));
    }

    @Test
    void sameKeyDifferentBodyIs422() {
        String key = UUID.randomUUID().toString();
        api.post("/v1/payments", apiKey, key, paymentBody(100));

        Response r = api.post("/v1/payments", apiKey, key, paymentBody(200));

        assertThat(r.status()).isEqualTo(422);
        assertThat(r.code()).isEqualTo("idempotency_key_reused");
        assertThat(count("SELECT count(*) FROM core.payment WHERE merchant_id = '" + merchantId + "'")).isEqualTo(1);
    }

    @Test
    void sameKeyOnAnotherPathIs422() {
        seedWallet(1_000);
        String paymentId = createPayment(100).str("id");
        String key = UUID.randomUUID().toString();
        api.post("/v1/payments/" + paymentId + "/authorize", apiKey, key, Map.of());

        Response r = api.post("/v1/payments/" + paymentId + "/void", apiKey, key, Map.of());

        assertThat(r.status()).isEqualTo(422);
        assertThat(r.code()).isEqualTo("idempotency_key_reused");
    }

    @Test
    void keysAreScopedPerMerchant() {
        String otherKey = api.post("/v1/merchants", null, Map.of("name", "Other")).str("api_key");
        String key = UUID.randomUUID().toString();

        Response mine = api.post("/v1/customers", apiKey, key, Map.of("name", "Bob"));
        Response theirs = api.post("/v1/customers", otherKey, key, Map.of("name", "Bob"));

        assertThat(mine.status()).isEqualTo(201);
        assertThat(theirs.status()).isEqualTo(201);
        assertThat(theirs.str("id")).isNotEqualTo(mine.str("id"));
    }

    @Test
    void sameKeyInParallelProcessesOnceAndEveryoneGetsTheSameResponse() throws Exception {
        seedWallet(1_000);
        String paymentId = createPayment(300).str("id");
        String key = UUID.randomUUID().toString();
        List<Callable<Response>> tasks = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            tasks.add(() -> api.post("/v1/payments/" + paymentId + "/authorize", apiKey, key, Map.of()));
        }

        List<Response> responses = Concurrently.run(tasks);

        assertThat(responses).allSatisfy(r -> {
            assertThat(r.status()).isEqualTo(200);
            assertThat(r.body()).isEqualTo(responses.get(0).body());
        });
        assertThat(entryTypesFor(paymentId)).containsExactly("PAYMENT_AUTHORIZED");
        assertThat(balance(held)).isEqualTo(300);
        assertThat(count("SELECT count(*) FROM core.idempotency_key WHERE key = '" + key + "'")).isEqualTo(1);
    }

    @Test
    void serverErrorRollsEverythingBackAndFreesTheKey() {
        seedWallet(1_000);
        String paymentId = createPayment(300).str("id");
        String key = UUID.randomUUID().toString();
        // Fails after the journal entry is already written, so the rollback has something to undo.
        jdbc.sql("""
                CREATE FUNCTION core.test_fail_authorize() RETURNS trigger LANGUAGE plpgsql AS
                $$ BEGIN RAISE EXCEPTION 'injected failure'; END $$
                """).update();
        jdbc.sql("""
                CREATE TRIGGER test_fail_authorize BEFORE UPDATE ON core.payment
                FOR EACH ROW WHEN (NEW.status = 'AUTHORIZED') EXECUTE FUNCTION core.test_fail_authorize()
                """).update();
        Response failed;
        try {
            failed = api.post("/v1/payments/" + paymentId + "/authorize", apiKey, key, Map.of());
        } finally {
            jdbc.sql("DROP TRIGGER test_fail_authorize ON core.payment").update();
            jdbc.sql("DROP FUNCTION core.test_fail_authorize()").update();
        }

        assertThat(failed.status()).isEqualTo(500);
        assertThat(entryTypesFor(paymentId)).isEmpty();
        assertThat(balance(held)).isZero();
        assertThat(count("SELECT count(*) FROM core.idempotency_key WHERE key = '" + key + "'")).isZero();

        Response retry = api.post("/v1/payments/" + paymentId + "/authorize", apiKey, key, Map.of());

        assertThat(retry.status()).isEqualTo(200);
        assertThat(retry.str("status")).isEqualTo("AUTHORIZED");
        assertThat(entryTypesFor(paymentId)).containsExactly("PAYMENT_AUTHORIZED");
    }

    @Test
    void aDeclinedResultIsStoredAndReplayed() {
        String paymentId = createPayment(500).str("id");
        String key = UUID.randomUUID().toString();

        Response declined = api.post("/v1/payments/" + paymentId + "/authorize", apiKey, key, Map.of());
        seedWallet(10_000); // the customer could pay now, but the committed result must not change
        Response replay = api.post("/v1/payments/" + paymentId + "/authorize", apiKey, key, Map.of());

        assertThat(declined.status()).isEqualTo(200);
        assertThat(declined.str("status")).isEqualTo("DECLINED");
        assertThat(replay.body()).isEqualTo(declined.body());
        assertThat(entryTypesFor(paymentId)).isEmpty();
    }

    @Test
    void aClientErrorIsNotStoredSoTheKeyCanBeUsedAgainWithACorrectedRequest() {
        String key = UUID.randomUUID().toString();

        Response bad = api.post("/v1/payments", apiKey, key, paymentBody(0));
        Response corrected = api.post("/v1/payments", apiKey, key, paymentBody(100));

        assertThat(bad.status()).isEqualTo(400);
        assertThat(corrected.status()).isEqualTo(201);
    }
}
