package io.github.i1ich.mateledger.payments;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.i1ich.mateledger.support.ApiClient.Response;
import java.util.Map;
import java.util.UUID;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Auth, ownership and validation: all answered with application/problem+json and a stable code. */
class PaymentApiErrorsTest extends PaymentsTestBase {

    @Test
    void missingApiKeyIs401() {
        Response r = api.post("/v1/payments", null, Map.of("customer_id", customerId, "amount", 1, "currency", "USD"));
        assertThat(r.status()).isEqualTo(401);
        assertThat(r.code()).isEqualTo("unauthorized");
    }

    @Test
    void unknownApiKeyIs401() {
        Response r = api.get("/v1/payments/" + UUID.randomUUID(), "mk_test_not-a-real-key");
        assertThat(r.status()).isEqualTo(401);
    }

    @Test
    void unknownPaymentIs404() {
        Response r = api.get("/v1/payments/" + UUID.randomUUID(), apiKey);
        assertThat(r.status()).isEqualTo(404);
        assertThat(r.code()).isEqualTo("not_found");
    }

    @Test
    void anotherMerchantCannotSeeOrMoveThePayment() {
        seedWallet(1_000);
        String id = createPayment(100).str("id");
        String otherKey = api.post("/v1/merchants", null, Map.of("name", "Other shop")).str("api_key");

        assertThat(api.get("/v1/payments/" + id, otherKey).status()).isEqualTo(404);
        assertThat(api.post("/v1/payments/" + id + "/authorize", otherKey, Map.of()).status()).isEqualTo(404);
        assertThat(api.get("/v1/accounts/" + available + "/balance", otherKey).status()).isEqualTo(404);
    }

    @Test
    void merchantCannotChargeAnotherMerchantsCustomer() {
        String otherKey = api.post("/v1/merchants", null, Map.of("name", "Other shop")).str("api_key");

        Response r = api.post("/v1/payments", otherKey, Map.of("customer_id", customerId, "amount", 100, "currency", "USD"));

        assertThat(r.status()).isEqualTo(404);
    }

    @Test
    void platformAccountsAreNotVisible() {
        Response r = api.get("/v1/accounts/" + platformAccount("BANK_CASH") + "/balance", apiKey);
        assertThat(r.status()).isEqualTo(404);
    }

    @Test
    void onlyUsdIsAccepted() {
        Response r = api.post("/v1/payments", apiKey, Map.of("customer_id", customerId, "amount", 100, "currency", "EUR"));
        assertThat(r.status()).isEqualTo(422);
        assertThat(r.code()).isEqualTo("unsupported_currency");
    }

    @Test
    void nonPositiveAmountIs400() {
        Response r = api.post("/v1/payments", apiKey, Map.of("customer_id", customerId, "amount", 0, "currency", "USD"));
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.code()).isEqualTo("validation_error");
    }

    @Test
    void missingFieldsAre400() {
        Response r = api.post("/v1/payments", apiKey, Map.of("amount", 100));
        assertThat(r.status()).isEqualTo(400);
        assertThat(r.code()).isEqualTo("validation_error");
    }

    @Test
    void merchantApiKeyIsStoredOnlyAsHash() {
        Response merchant = api.post("/v1/merchants", null, Map.of("name", "Hash check"));
        String key = merchant.str("api_key");

        assertThat(key).startsWith("mk_test_");
        Long plainMatches = jdbc.sql("SELECT count(*) FROM core.merchant WHERE encode(api_key_hash, 'escape') LIKE ?")
                .param("%" + key + "%").query(Long.class).single();
        assertThat(plainMatches).isZero();
    }

    /** Leniency here would capture the whole payment although the client asked for something else. */
    @Test
    void misspelledOrMistypedAmountMovesNoMoney() {
        String id = authorizedPayment(1_000, 100);

        for (Map<String, ?> body : List.<Map<String, ?>>of(Map.of("amout", 10), Map.of("amount", ""),
                Map.of("amount", "10"), Map.of("amount", 10.9), Map.of("amount", true))) {
            Response r = api.post("/v1/payments/" + id + "/capture", apiKey, body);
            assertThat(r.status()).as(body.toString()).isEqualTo(400);
            assertThat(r.code()).isEqualTo("validation_error");
        }

        assertThat(api.get("/v1/payments/" + id, apiKey).str("status")).isEqualTo("AUTHORIZED");
        assertThat(balance(held)).isEqualTo(100);
    }
}
