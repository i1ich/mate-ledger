package io.github.i1ich.mateledger.payments;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.i1ich.mateledger.IntegrationTest;
import io.github.i1ich.mateledger.ledger.JournalEntry;
import io.github.i1ich.mateledger.ledger.Ledger;
import io.github.i1ich.mateledger.ledger.Posting;
import io.github.i1ich.mateledger.support.ApiClient;
import io.github.i1ich.mateledger.support.ApiClient.Response;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * Every test gets a fresh merchant and customer created through the API, and a wallet seeded
 * with a direct ledger entry (deposits arrive in Evening 6).
 */
public abstract class PaymentsTestBase extends IntegrationTest {

    protected static final long FEE_BPS = 200; // 2%, from application.yml

    @LocalServerPort
    protected int port;

    @Autowired
    protected Ledger ledger;

    protected ApiClient api;
    protected String apiKey;
    protected String merchantId;
    protected long merchantPayable;
    protected String customerId;
    protected long available;
    protected long held;

    @BeforeEach
    void merchantAndCustomer() {
        api = new ApiClient(port);

        Response merchant = api.post("/v1/merchants", null, Map.of("name", "Test shop"));
        assertThat(merchant.status()).isEqualTo(201);
        apiKey = merchant.str("api_key");
        merchantId = merchant.str("id");
        merchantPayable = merchant.num("payable_account_id");

        Response customer = api.post("/v1/customers", apiKey, Map.of("name", "Alice"));
        assertThat(customer.status()).isEqualTo(201);
        customerId = customer.str("id");
        available = customer.body().get("accounts").get("available").asLong();
        held = customer.body().get("accounts").get("held").asLong();
    }

    protected void seedWallet(long amount) {
        ledger.post(new JournalEntry("TEST_SEED", UUID.randomUUID().toString(), List.of(
                Posting.debit(platformAccount("BANK_CASH"), amount, "USD"),
                Posting.credit(available, amount, "USD"))));
    }

    /** Merchant income from elsewhere, e.g. other sales: needed to refund the fee the platform keeps. */
    protected void creditMerchant(long amount) {
        ledger.post(new JournalEntry("TEST_SEED", UUID.randomUUID().toString(), List.of(
                Posting.debit(platformAccount("BANK_CASH"), amount, "USD"),
                Posting.credit(merchantPayable, amount, "USD"))));
    }

    /** Simulates a payout that already left the platform (payouts arrive in Evening 6). */
    protected void drainMerchant(long amount) {
        ledger.post(new JournalEntry("TEST_DRAIN", UUID.randomUUID().toString(), List.of(
                Posting.debit(merchantPayable, amount, "USD"),
                Posting.credit(platformAccount("BANK_CASH"), amount, "USD"))));
    }

    protected long platformAccount(String code) {
        return jdbc.sql("SELECT id FROM core.account WHERE code = ? AND owner_type = 'PLATFORM' AND currency = 'USD'")
                .param(code).query(Long.class).single();
    }

    protected long balance(long accountId) {
        return ledger.balance(accountId).amount();
    }

    protected Response createPayment(long amount) {
        Response r = api.post("/v1/payments", apiKey, Map.of("customer_id", customerId, "amount", amount, "currency", "USD"));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        return r;
    }

    protected Response action(String paymentId, String action) {
        return action(paymentId, action, null);
    }

    protected Response action(String paymentId, String action, Long amount) {
        Map<String, Object> body = new HashMap<>();
        if (amount != null) {
            body.put("amount", amount);
        }
        return api.post("/v1/payments/" + paymentId + "/" + action, apiKey, body);
    }

    /** Payment created and authorized against a freshly seeded wallet. */
    protected String authorizedPayment(long seed, long amount) {
        seedWallet(seed);
        String id = createPayment(amount).str("id");
        Response r = action(id, "authorize");
        assertThat(r.str("status")).as(r.body().toString()).isEqualTo("AUTHORIZED");
        return id;
    }

    /** Journal entries posted for this payment (any entry type). */
    protected List<String> entryTypesFor(String paymentId) {
        return jdbc.sql("""
                SELECT entry_type FROM core.journal_entry
                WHERE reference = :id
                   OR reference IN (SELECT id::text FROM core.payment_refund WHERE payment_id = :id::uuid)
                ORDER BY id
                """).param("id", paymentId).query(String.class).list();
    }
}
