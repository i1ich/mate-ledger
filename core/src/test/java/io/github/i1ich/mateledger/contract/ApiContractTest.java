package io.github.i1ich.mateledger.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.i1ich.mateledger.ach.AchTestBase;
import io.github.i1ich.mateledger.support.Contract;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Walks every operation of api/openapi.yaml through every status and error code it documents. The
 * other tests check what they happen to receive; this one proves that nothing in the contract is
 * made up. Left out: 500, and 413 (docs/spec.md, "Known divergences").
 */
class ApiContractTest extends AchTestBase {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String NOBODY = UUID.randomUUID().toString();
    private static final String RESULTS = "line_id,reference,type,outcome,return_code,date,amount,currency\n";
    private static final String STATEMENT = "line_id,date,reference,amount,description\n";

    private final Map<String, TreeSet<String>> statuses = new TreeMap<>();
    private final Map<String, TreeSet<String>> codes = new TreeMap<>();

    @Test
    void everyDocumentedStatusErrorCodeAndEventHappens() throws Exception {
        merchantsAndCustomers();
        payments();
        webhookEndpoints();
        depositsPayoutsAndFiles();
        reconciliation();

        for (Contract.Operation operation : Contract.operations()) {
            TreeSet<String> documented = operation.statuses();
            documented.removeAll(List.of("413", "500"));
            assertThat(statuses.get(operation.id())).as(operation.id() + " statuses").isEqualTo(documented);
            TreeSet<String> documentedCodes = operation.errorCodes();
            documentedCodes.removeAll(List.of("http_413", "internal_error"));
            assertThat(codes.get(operation.id())).as(operation.id() + " error codes").isEqualTo(documentedCodes);
        }
        everyEventMatchesItsSchema();
    }

    @Test
    void bankSimWritesFilesOfTheDocumentedFormat() throws IOException {
        try (var files = Files.list(Path.of("../go/internal/banksim/testdata"))) {
            List<Path> csv = files.filter(f -> f.toString().endsWith(".csv")).toList();
            assertThat(csv).isNotEmpty();
            for (Path file : csv) {
                String[] name = file.getFileName().toString().split("\\.");
                Contract.checkBankFile(name[name.length - 2], Files.readString(file));
            }
        }
    }

    /** Without this, a schema that accepts everything would make the tests above pass. */
    @Test
    void schemasRejectWhatTheyShould() throws Exception {
        ObjectNode payment = (ObjectNode) createPayment(100).body();
        Contract.checkComponent("Payment", payment);

        rejects("Payment", payment.deepCopy().put("undocumented", 1));
        rejects("Payment", payment.deepCopy().put("id", "not-a-uuid"));
        rejects("Payment", payment.deepCopy().put("amount", 1.5));
        rejects("Payment", payment.deepCopy().put("status", "PAID"));
        rejects("Payment", payment.deepCopy().put("status", "DECLINED")); // without a decline_code
        rejects("Payment", payment.deepCopy().put("status", "CAPTURED")); // with nothing captured

        ObjectNode event = JsonMapper.shared().createObjectNode().put("id", NOBODY)
                .put("type", "payment.created").put("created_at", "2026-01-05T00:00:00Z");
        event.putObject("data").set("payment", payment);
        Contract.checkComponent("WebhookEvent", event);
        rejects("WebhookEvent", event.deepCopy().put("type", "payment.voided")); // the payment is CREATED

        assertThatThrownBy(() -> Contract.checkResponse("GET", "/v1/payments/" + NOBODY, 418, null))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> Contract.checkBankFile("results", RESULTS + result(NOBODY, "DEBIT", "LOST", 1)))
                .isInstanceOf(AssertionError.class);
    }

    private static void rejects(String schema, JsonNode value) {
        assertThatThrownBy(() -> Contract.checkComponent(schema, value)).isInstanceOf(AssertionError.class);
    }

    private void merchantsAndCustomers() throws Exception {
        String name = "{\"name\":\"Contract\"}";
        post("/v1/merchants", null, name);
        post("/v1/merchants", null, "{}");
        call("POST", "/v1/merchants", null, null, "application/json", name);

        post("/v1/customers", apiKey, name);
        commonWriteErrors("/v1/customers", name);

        get("/v1/accounts/" + available + "/balance", apiKey);
        get("/v1/accounts/" + available + "/balance", null);
        get("/v1/accounts/abc/balance", apiKey);
        get("/v1/accounts/" + platformAccount("BANK_CASH") + "/balance", apiKey);
    }

    private void payments() throws Exception {
        seedWallet(1_000);
        String create = payment(customerId, 100, "USD");
        commonWriteErrors("/v1/payments", create);
        post("/v1/payments", apiKey, payment(NOBODY, 100, "USD"));
        post("/v1/payments", apiKey, payment(customerId, 100, "EUR"));

        String captured = post("/v1/payments", apiKey, create).get("id").asString();
        String voided = post("/v1/payments", apiKey, create).get("id").asString();
        String declined = post("/v1/payments", apiKey, payment(customerId, 5_000, "USD")).get("id").asString();
        get("/v1/payments/" + captured, apiKey);
        get("/v1/payments/" + captured, null);
        get("/v1/payments/" + NOBODY, apiKey);
        get("/v1/payments/abc", apiKey);

        for (String action : List.of("authorize", "void", "capture", "refund")) {
            commonWriteErrors("/v1/payments/" + NOBODY + "/" + action, "{}");
            post("/v1/payments/" + NOBODY + "/" + action, apiKey, "{}");
            post("/v1/payments/abc/" + action, apiKey, "{}");
        }
        // Too early.
        post("/v1/payments/" + captured + "/capture", apiKey, "{}");
        post("/v1/payments/" + captured + "/refund", apiKey, "{}");
        for (String id : List.of(captured, voided, declined)) {
            post("/v1/payments/" + id + "/authorize", apiKey, "{}");
        }
        post("/v1/payments/" + captured + "/authorize", apiKey, "{}");
        post("/v1/payments/" + voided + "/void", apiKey, "{}");
        post("/v1/payments/" + voided + "/void", apiKey, "{}");
        post("/v1/payments/" + captured + "/capture", apiKey, "{\"amount\":101}");
        post("/v1/payments/" + captured + "/capture", apiKey, "{\"amount\":80}");
        post("/v1/payments/" + captured + "/refund", apiKey, "{\"amount\":81}");
        post("/v1/payments/" + captured + "/refund", apiKey, "{\"amount\":30}");
        // The merchant got 80 less the fee, so the rest is not covered yet.
        post("/v1/payments/" + captured + "/refund", apiKey, "{}");
        creditMerchant(10);
        post("/v1/payments/" + captured + "/refund", apiKey, "{}");
    }

    private void webhookEndpoints() throws Exception {
        String create = "{\"url\":\"https://example.com/hook\"}";
        commonWriteErrors("/v1/webhook-endpoints", create);
        String id = post("/v1/webhook-endpoints", apiKey, create).get("id").asString();
        String rotate = "/v1/webhook-endpoints/" + id + "/rotate-secret";
        commonWriteErrors(rotate, "{}");
        post(rotate, apiKey, "{}");
        post("/v1/webhook-endpoints/" + NOBODY + "/rotate-secret", apiKey, "{}");
        post("/v1/webhook-endpoints/abc/rotate-secret", apiKey, "{}");
    }

    private void depositsPayoutsAndFiles() throws Exception {
        commonWriteErrors("/v1/deposits", transfer(customerId, 100, "USD"));
        post("/v1/deposits", apiKey, transfer(NOBODY, 100, "USD"));
        post("/v1/deposits", apiKey, transfer(customerId, 100, "EUR"));
        post("/v1/deposits", apiKey, "{}");
        commonWriteErrors("/v1/payouts", transfer(null, 100, "USD"));
        post("/v1/payouts", apiKey, transfer(null, 100, "EUR"));
        post("/v1/payouts", apiKey, "{}");
        post("/v1/payouts", apiKey, transfer(null, 1_000_000, "USD")); // rejected
        creditMerchant(300);
        String payout = submittedPayout(100);
        String deposit = submittedDeposit(100);
        post("/v1/payouts", apiKey, transfer(null, 1, "USD"));
        post("/v1/deposits", apiKey, transfer(customerId, 1, "USD"));

        String build = "/internal/ach/batches?date=2026-01-05";
        call("POST", build, null, null, null, null);
        call("POST", "/internal/ach/batches", INTERNAL_KEY, null, null, null);
        HttpResponse<String> batch = call("POST", build, INTERNAL_KEY, null, null, null);
        assertThat(Contract.checkBankFile("batch", batch.body())).isGreaterThanOrEqualTo(4);
        String batchId = batch.headers().firstValue("Mate-Batch-Id").orElseThrow();
        get("/internal/ach/batches/" + batchId, INTERNAL_KEY);
        get("/internal/ach/batches/" + batchId, null);
        get("/internal/ach/batches/" + NOBODY, INTERNAL_KEY);
        get("/internal/ach/batches/abc", INTERNAL_KEY);

        String good = result(deposit, "DEBIT", "SETTLED", 100) + result(payout, "CREDIT", "SETTLED", 100)
                + result(deposit, "DEBIT", "RETURNED", 100) + result(payout, "CREDIT", "RETURNED", 100);
        Contract.checkBankFile("results", RESULTS + good);
        String path = "/internal/ach/results";
        file(path, null, RESULTS);
        file(path, INTERNAL_KEY, "nonsense");
        file(path, INTERNAL_KEY, RESULTS + result(NOBODY, "DEBIT", "SETTLED", 1));
        file(path, INTERNAL_KEY, RESULTS + result(deposit, "DEBIT", "SETTLED", 1));
        file(path, INTERNAL_KEY, RESULTS + good);
        file(path, INTERNAL_KEY, RESULTS + "again-" + result(deposit, "DEBIT", "SETTLED", 100));
    }

    private void reconciliation() throws Exception {
        LocalDate date = LocalDate.of(2100, 1, 1).plusDays(ThreadLocalRandom.current().nextInt(1_000_000));
        String line = UUID.randomUUID() + "," + date + ",UNKNOWN,-25,bank fee\n";
        Contract.checkBankFile("statement", STATEMENT + line);
        file("/internal/statements", null, STATEMENT);
        file("/internal/statements", INTERNAL_KEY, "nonsense");
        file("/internal/statements", INTERNAL_KEY, STATEMENT + line);

        call("POST", "/internal/recon/runs?date=" + date, null, null, null, null);
        call("POST", "/internal/recon/runs", INTERNAL_KEY, null, null, null);
        call("POST", "/internal/recon/runs?date=" + date, INTERNAL_KEY, null, null, null);
        get("/internal/recon/breaks", null);
        get("/internal/recon/breaks?date=tomorrow", INTERNAL_KEY);
        JsonNode breaks = JsonMapper.shared()
                .readTree(get("/internal/recon/breaks?date=" + date, INTERNAL_KEY).body());

        String resolve = "/internal/recon/breaks/" + breaks.get(0).get("id").asString() + "/resolve";
        String reason = "{\"reason\":\"bank fee\"}";
        post(resolve, null, reason);
        post(resolve, INTERNAL_KEY, "{}");
        post(resolve, INTERNAL_KEY, reason);
        post(resolve, INTERNAL_KEY, reason);
        post("/internal/recon/breaks/" + NOBODY + "/resolve", INTERNAL_KEY, reason);
    }

    /** Builds the body as the dispatcher does (go/internal/dispatcher, {@code envelope}). */
    private void everyEventMatchesItsSchema() {
        TreeSet<String> seen = new TreeSet<>();
        jdbc.sql("SELECT id, event_type, created_at, payload FROM core.outbox_event WHERE merchant_id = ?::uuid")
                .param(merchantId)
                .query((rs, row) -> {
                    ObjectNode event = JsonMapper.shared().createObjectNode()
                            .put("id", rs.getString(1))
                            .put("type", rs.getString(2))
                            .put("created_at", rs.getTimestamp(3).toInstant().toString());
                    event.set("data", JsonMapper.shared().readTree(rs.getString(4)));
                    return event;
                })
                .list()
                .forEach(event -> {
                    Contract.checkComponent("WebhookEvent", event);
                    seen.add(event.get("type").asString());
                });
        assertThat(seen).containsExactlyInAnyOrder(
                "payment.created", "payment.authorized", "payment.declined", "payment.captured", "payment.voided",
                "payment.refunded", "deposit.submitted", "deposit.settled", "deposit.returned",
                "payout.submitted", "payout.rejected", "payout.settled", "payout.returned");
    }

    /** What every idempotent /v1 write answers: no API key, no Idempotency-Key, a reused one. */
    private void commonWriteErrors(String path, String body) throws Exception {
        post(path, null, body);
        call("POST", path, apiKey, null, "application/json", body);
        if (!path.contains("/payments/") && !path.endsWith("/rotate-secret")) {
            post(path, apiKey, "{");
        }
        String key = UUID.randomUUID().toString();
        call("POST", "/v1/customers", apiKey, key, "application/json", "{\"name\":\"the key's first use\"}");
        call("POST", path, apiKey, key, "application/json", body);
    }

    private static String payment(String customer, long amount, String currency) {
        return "{\"customer_id\":\"%s\",\"amount\":%d,\"currency\":\"%s\"}".formatted(customer, amount, currency);
    }

    private static String transfer(String customer, long amount, String currency) {
        String owner = customer == null ? "" : "\"customer_id\":\"" + customer + "\",";
        return "{%s\"amount\":%d,\"currency\":\"%s\",\"account_number\":\"1234567800\"}"
                .formatted(owner, amount, currency);
    }

    private static String result(String id, String type, String outcome, long amount) {
        return "%s-%s,%s,%s,%s,%s,2026-01-05,%d,USD\n"
                .formatted(id, outcome, id, type, outcome, outcome.equals("RETURNED") ? "R01" : "", amount);
    }

    private HttpResponse<String> get(String path, String key) throws Exception {
        return call("GET", path, key, null, null, null);
    }

    private JsonNode post(String path, String key, String body) throws Exception {
        return JsonMapper.shared().readTree(
                call("POST", path, key, UUID.randomUUID().toString(), "application/json", body).body());
    }

    private void file(String path, String key, String csv) throws Exception {
        call("POST", path, key, null, "text/csv", csv);
    }

    private HttpResponse<String> call(String method, String path, String key, String idempotencyKey,
                                      String contentType, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (key != null) {
            request.header("Authorization", "Bearer " + key);
        }
        if (idempotencyKey != null) {
            request.header("Idempotency-Key", idempotencyKey);
        }
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        request.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());

        boolean json = response.headers().firstValue("Content-Type").orElse("").contains("json");
        JsonNode parsed = json ? JsonMapper.shared().readTree(response.body()) : null;
        Contract.checkResponse(method, path, response.statusCode(), parsed);
        assertThat(response.headers().firstValue("X-Correlation-Id")).isPresent();

        String operation = Contract.operation(method, path).id();
        statuses.computeIfAbsent(operation, o -> new TreeSet<>()).add(String.valueOf(response.statusCode()));
        codes.computeIfAbsent(operation, o -> new TreeSet<>());
        if (response.statusCode() >= 400) {
            codes.get(operation).add(parsed.get("code").asString());
        }
        return response;
    }
}
