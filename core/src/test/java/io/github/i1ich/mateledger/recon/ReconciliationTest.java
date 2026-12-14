package io.github.i1ich.mateledger.recon;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.i1ich.mateledger.ach.AchTestBase;
import io.github.i1ich.mateledger.support.ApiClient.Response;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reconciliation of statement lines against BANK_CASH postings. Every test works on a business date
 * of its own, so what other tests put into the shared database cannot show up in it.
 */
class ReconciliationTest extends AchTestBase {

    private static final String RESULTS = "line_id,reference,type,outcome,return_code,date,amount,currency";
    private static final String STATEMENT = "line_id,date,reference,amount,description";

    private LocalDate date;
    private String depositId;
    private String payoutId;

    /** A settled deposit of 100 and a settled payout of 98 on {@link #date}. */
    @BeforeEach
    void settledDay() {
        date = LocalDate.of(2100, 1, 1).plusDays(ThreadLocalRandom.current().nextInt(1_000_000));
        depositId = submittedDeposit(100);
        creditMerchant(98);
        payoutId = submittedPayout(98);
        buildBatch(date.toString());
        loadResults(result(depositId, "DEBIT", "SETTLED", 100), result(payoutId, "CREDIT", "SETTLED", 98));
    }

    @Test
    void cleanDayHasNoBreaks() {
        loadStatement(line(depositId, "-S", 100), line(payoutId, "-S", -98));

        JsonNode run = run();

        assertThat(run.get("matched").asInt()).isEqualTo(2);
        assertThat(run.get("open_breaks").asInt()).isZero();
        assertThat(breaks()).isEmpty();
    }

    @Test
    void lineTheBankDoesNotReportIsMissingInBank() {
        loadStatement(line(depositId, "-S", 100));

        run();

        assertSingleBreak("MISSING_IN_BANK", payoutId, null, -98L);
    }

    @Test
    void lineTheLedgerDoesNotKnowIsMissingInLedger() {
        String stranger = UUID.randomUUID().toString();
        loadStatement(line(depositId, "-S", 100), line(payoutId, "-S", -98), line(stranger, "-X", 5));

        run();

        assertSingleBreak("MISSING_IN_LEDGER", stranger, 5L, null);
    }

    @Test
    void differentAmountIsOneMismatchNotTwoBreaks() {
        loadStatement(line(depositId, "-S", 101), line(payoutId, "-S", -98));

        run();

        assertSingleBreak("AMOUNT_MISMATCH", depositId, 101L, 100L);
    }

    @Test
    void secondLineForTheSameMoneyIsADuplicate() {
        loadStatement(line(depositId, "-S", 100), line(depositId, "-S-D", 100), line(payoutId, "-S", -98));

        run();

        assertSingleBreak("DUPLICATE", depositId, 100L, null);
    }

    @Test
    void lateReturnOnItsOwnDateMatches() {
        LocalDate later = date.plusDays(2);
        loadResults("%s-R,%s,DEBIT,RETURNED,R01,%s,100,USD".formatted(depositId, depositId, later));
        loadStatement(line(depositId, "-S", 100), line(payoutId, "-S", -98),
                "%s-R,%s,%s,-100,ACH debit returned R01".formatted(depositId, later, depositId));

        assertThat(run(date).get("open_breaks").asInt()).isZero();
        JsonNode second = run(later);
        assertThat(second.get("matched").asInt()).isEqualTo(1);
        assertThat(second.get("open_breaks").asInt()).isZero();
    }

    @Test
    void runningAgainDoesNotDuplicateBreaks() {
        loadStatement(line(depositId, "-S", 101));
        run();
        List<String> first = breaks().stream().map(b -> b.get("id").asString()).toList();

        run();

        assertThat(first).hasSize(2);
        assertThat(breaks()).extracting(b -> b.get("id").asString()).containsExactlyElementsOf(first);
    }

    @Test
    void breakThatNoLongerReproducesIsCleared() {
        run();
        assertThat(breaks()).hasSize(2);

        loadStatement(line(depositId, "-S", 100), line(payoutId, "-S", -98));
        JsonNode second = run();

        assertThat(second.get("open_breaks").asInt()).isZero();
        assertThat(breaks()).extracting(b -> b.get("status").asString()).containsOnly("CLEARED");
    }

    @Test
    void resolveNeedsAReason() {
        loadStatement(line(depositId, "-S", 100));
        run();
        String id = breaks().getFirst().get("id").asString();

        assertThat(resolve(id, null).status()).isEqualTo(400);
        assertThat(resolve(id, "{}").status()).isEqualTo(400);
        assertThat(resolve(id, "{\"reason\": \"  \"}").status()).isEqualTo(400);
        assertThat(breaks().getFirst().get("status").asString()).isEqualTo("OPEN");

        FileResponse ok = resolve(id, "{\"reason\": \"bank confirmed, posting on the next statement\"}");

        assertThat(ok.status()).as(ok.body()).isEqualTo(200);
        assertThat(breaks().getFirst().get("status").asString()).isEqualTo("RESOLVED");
        assertThat(breaks().getFirst().get("resolution_reason").asString()).startsWith("bank confirmed");
        assertThat(resolve(id, "{\"reason\": \"again\"}").status()).isEqualTo(409);
        // A resolved break stays resolved even though the difference is still there.
        assertThat(run().get("open_breaks").asInt()).isZero();
        assertThat(breaks()).hasSize(1);
    }

    @Test
    void unknownBreakIsNotFound() {
        assertThat(resolve(UUID.randomUUID().toString(), "{\"reason\": \"x\"}").status()).isEqualTo(404);
    }

    @Test
    void reconEndpointsNeedTheInternalKey() {
        assertThat(internalPost("/internal/recon/runs?date=" + date, apiKey, null).status()).isEqualTo(401);
        assertThat(api.get("/internal/recon/breaks", apiKey).status()).isEqualTo(401);
    }

    // Helpers -------------------------------------------------------------------------------

    private static String result(String id, String type, String outcome, long amount) {
        return "%s-S,%s,%s,%s,,2026-01-05,%d,USD".formatted(id, id, type, outcome, amount);
    }

    private String line(String reference, String suffix, long amount) {
        return "%s%s,%s,%s,%d,test line".formatted(reference, suffix, date, reference, amount);
    }

    private void loadResults(String... lines) {
        // The bank's date of a settlement is the business date of the journal entries it causes.
        List<String> dated = new ArrayList<>();
        for (String line : lines) {
            dated.add(line.replace(",2026-01-05,", "," + date + ","));
        }
        load("/internal/ach/results", RESULTS, dated);
    }

    private void loadStatement(String... lines) {
        load("/internal/statements", STATEMENT, List.of(lines));
    }

    private void load(String path, String header, List<String> lines) {
        FileResponse r = internalPost(path, INTERNAL_KEY, header + "\n" + String.join("\n", lines) + "\n");
        assertThat(r.status()).as(r.body()).isEqualTo(200);
    }

    private JsonNode run() {
        return run(date);
    }

    private JsonNode run(LocalDate day) {
        FileResponse r = internalPost("/internal/recon/runs?date=" + day, INTERNAL_KEY, null);
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return JsonMapper.shared().readTree(r.body());
    }

    private List<JsonNode> breaks() {
        Response r = api.get("/internal/recon/breaks?date=" + date, INTERNAL_KEY);
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        List<JsonNode> found = new ArrayList<>();
        r.body().forEach(found::add);
        return found;
    }

    private void assertSingleBreak(String type, String reference, Long statementAmount, Long ledgerAmount) {
        assertThat(breaks()).singleElement().satisfies(b -> {
            assertThat(b.get("type").asString()).isEqualTo(type);
            assertThat(b.get("reference").asString()).isEqualTo(reference);
            assertThat(b.get("status").asString()).isEqualTo("OPEN");
            assertThat(amount(b, "statement_amount")).isEqualTo(statementAmount);
            assertThat(amount(b, "ledger_amount")).isEqualTo(ledgerAmount);
        });
    }

    private static Long amount(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asLong();
    }

    private FileResponse resolve(String id, String json) {
        var request = org.springframework.web.client.RestClient.create("http://localhost:" + port).post()
                .uri("/internal/recon/breaks/" + id + "/resolve")
                .header("Authorization", "Bearer " + INTERNAL_KEY);
        if (json != null) {
            request.contentType(org.springframework.http.MediaType.APPLICATION_JSON).body(json);
        }
        return request.exchange((req, res) -> new FileResponse(res.getStatusCode().value(), null,
                res.bodyTo(String.class)));
    }

}
