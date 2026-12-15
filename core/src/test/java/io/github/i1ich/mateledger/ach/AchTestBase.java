package io.github.i1ich.mateledger.ach;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.i1ich.mateledger.payments.PaymentsTestBase;
import io.github.i1ich.mateledger.support.ApiClient.Response;
import io.github.i1ich.mateledger.support.Contract;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** Deposits, payouts and the /internal file endpoints, on top of the merchant and customer setup. */
public abstract class AchTestBase extends PaymentsTestBase {

    /** Matches application.properties of the test classpath. */
    protected static final String INTERNAL_KEY = "test-internal-key";

    public record FileResponse(int status, String batchId, String body) {
    }

    protected Response deposit(long amount, String accountNumber) {
        return api.post("/v1/deposits", apiKey, Map.of(
                "customer_id", customerId, "amount", amount, "currency", "USD", "account_number", accountNumber));
    }

    protected Response payout(long amount, String accountNumber) {
        return api.post("/v1/payouts", apiKey,
                Map.of("amount", amount, "currency", "USD", "account_number", accountNumber));
    }

    protected String submittedDeposit(long amount) {
        Response r = deposit(amount, "1234567800");
        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        return r.str("id");
    }

    protected String submittedPayout(long amount) {
        Response r = payout(amount, "9876543200");
        assertThat(r.str("status")).as(r.body().toString()).isEqualTo("SUBMITTED");
        return r.str("id");
    }

    protected FileResponse internalPost(String path, String key, String csv) {
        var request = RestClient.create("http://localhost:" + port).post().uri(path);
        if (key != null) {
            request.header("Authorization", "Bearer " + key);
        }
        if (csv != null) {
            request.contentType(MediaType.parseMediaType("text/csv")).body(csv);
        }
        return request.exchange((req, res) -> {
            String body = res.bodyTo(String.class);
            MediaType type = res.getHeaders().getContentType();
            boolean json = type != null && type.getSubtype().endsWith("json");
            Contract.checkResponse("POST", path, res.getStatusCode().value(),
                    json ? JsonMapper.shared().readTree(body) : null);
            return new FileResponse(res.getStatusCode().value(), res.getHeaders().getFirst("Mate-Batch-Id"), body);
        });
    }

    protected FileResponse buildBatch(String date) {
        FileResponse r = internalPost("/internal/ach/batches?date=" + date, INTERNAL_KEY, null);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return r;
    }

    /** Postings of every entry referencing this item, as "ENTRY_TYPE ACCOUNT_CODE signed-amount". */
    protected List<String> postingsFor(String reference) {
        return jdbc.sql("""
                SELECT e.entry_type || ' ' || a.code || ' ' || p.amount
                FROM core.journal_entry e
                JOIN core.posting p ON p.entry_id = e.id
                JOIN core.account a ON a.id = p.account_id
                WHERE e.reference = ?
                ORDER BY e.id, p.amount DESC
                """).param(reference).query(String.class).list();
    }

    protected List<String> eventTypesFor(String aggregateId) {
        return jdbc.sql("SELECT event_type FROM core.outbox_event WHERE aggregate_id = ? ORDER BY created_at")
                .param(aggregateId).query(String.class).list();
    }
}
