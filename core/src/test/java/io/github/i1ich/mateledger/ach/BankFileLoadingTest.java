package io.github.i1ich.mateledger.ach;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.i1ich.mateledger.support.ApiClient.Response;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Results and statement files, in the format bank-sim writes. */
class BankFileLoadingTest extends AchTestBase {

    private static final String RESULTS = "line_id,reference,type,outcome,return_code,date,amount,currency";
    private static final String STATEMENT = "line_id,date,reference,amount,description";

    // Deposits ------------------------------------------------------------------------------

    @Test
    void settledDepositIsAvailableAndInTheBank() {
        String id = batchedDeposit(100);

        load(results(settled(id, "DEBIT", 100)), 1, 0);

        assertThat(balance(available)).isEqualTo(100);
        assertThat(balance(pending())).isZero();
        assertThat(postingsFor(id)).containsExactly(
                "DEPOSIT_SUBMITTED ACH_RECEIVABLE 100", "DEPOSIT_SUBMITTED CUSTOMER_PENDING -100",
                "DEPOSIT_SETTLED_CASH BANK_CASH 100", "DEPOSIT_SETTLED_CASH ACH_RECEIVABLE -100",
                "DEPOSIT_FUNDS_RELEASED CUSTOMER_PENDING 100", "DEPOSIT_FUNDS_RELEASED CUSTOMER_AVAILABLE -100");
        assertThat(status("deposit", id)).isEqualTo("SETTLED");
        assertThat(eventTypesFor(id)).containsExactly("deposit.submitted", "deposit.settled");
    }

    @Test
    void depositReturnedBeforeSettlementLeavesNothing() {
        String id = batchedDeposit(100);

        load(results(returned(id, "DEBIT", "R01", 100)), 1, 0);

        assertThat(balance(available)).isZero();
        assertThat(balance(pending())).isZero();
        assertThat(postingsFor(id)).noneMatch(p -> p.contains("BANK_CASH")).contains(
                "DEPOSIT_RETURNED CUSTOMER_PENDING 100", "DEPOSIT_RETURNED ACH_RECEIVABLE -100");
        assertThat(status("deposit", id)).isEqualTo("RETURNED");
        assertThat(customerStatus()).isEqualTo("ACTIVE");
        assertThat(eventTypesFor(id)).containsExactly("deposit.submitted", "deposit.returned");
    }

    @Test
    void lateReturnAfterSpendingMakesTheCustomerNegativeAndRestricted() {
        String id = batchedDeposit(100);
        load(results(settled(id, "DEBIT", 100)), 1, 0);
        String payment = createPayment(100).str("id");
        action(payment, "authorize");
        action(payment, "capture");

        load(results(returned(id, "DEBIT", "R01", 100)), 1, 0);

        assertThat(balance(available)).isEqualTo(-100);
        assertThat(customerStatus()).isEqualTo("RESTRICTED");
        assertThat(postingsFor(id)).contains(
                "DEPOSIT_RETURNED_AFTER_SETTLEMENT CUSTOMER_AVAILABLE 100",
                "DEPOSIT_RETURNED_AFTER_SETTLEMENT BANK_CASH -100");
        Response next = action(createPayment(1).str("id"), "authorize");
        assertThat(next.str("decline_code")).isEqualTo("customer_restricted");
        assertThat(deposit(100, "1234567800").status()).isEqualTo(201);
    }

    @Test
    void lateReturnOfUnspentMoneyDoesNotRestrict() {
        String id = batchedDeposit(100);

        load(results(settled(id, "DEBIT", 100), returned(id, "DEBIT", "R01", 100)), 2, 0);

        assertThat(balance(available)).isZero();
        assertThat(customerStatus()).isEqualTo("ACTIVE");
    }

    // Payouts -------------------------------------------------------------------------------

    @Test
    void settledPayoutLeavesTheBank() {
        String id = batchedPayout(98);

        load(results(settled(id, "CREDIT", 98)), 1, 0);

        assertThat(postingsFor(id)).contains("PAYOUT_SETTLED PAYOUT_IN_TRANSIT 98", "PAYOUT_SETTLED BANK_CASH -98");
        assertThat(balance(merchantPayable)).isZero();
        assertThat(status("payout", id)).isEqualTo("SETTLED");
        assertThat(eventTypesFor(id)).containsExactly("payout.submitted", "payout.settled");
    }

    @Test
    void payoutReturnedBeforeSettlementGoesBackToTheMerchant() {
        String id = batchedPayout(98);

        load(results(returned(id, "CREDIT", "R03", 98)), 1, 0);

        assertThat(postingsFor(id)).noneMatch(p -> p.contains("BANK_CASH")).contains(
                "PAYOUT_RETURNED PAYOUT_IN_TRANSIT 98", "PAYOUT_RETURNED MERCHANT_PAYABLE -98");
        assertThat(balance(merchantPayable)).isEqualTo(98);
        assertThat(status("payout", id)).isEqualTo("RETURNED");
        assertThat(eventTypesFor(id)).containsExactly("payout.submitted", "payout.returned");
    }

    @Test
    void payoutReturnedAfterSettlementComesBackFromTheBank() {
        String id = batchedPayout(98);

        load(results(settled(id, "CREDIT", 98), returned(id, "CREDIT", "R01", 98)), 2, 0);

        assertThat(postingsFor(id)).contains("PAYOUT_RETURNED_AFTER_SETTLEMENT BANK_CASH 98",
                "PAYOUT_RETURNED_AFTER_SETTLEMENT MERCHANT_PAYABLE -98");
        assertThat(balance(merchantPayable)).isEqualTo(98);
    }

    // Idempotent loading --------------------------------------------------------------------

    @Test
    void sameFileTwiceChangesNothing() {
        String id = batchedDeposit(100);
        String file = results(settled(id, "DEBIT", 100));
        load(file, 1, 0);
        List<String> before = postingsFor(id);

        JsonNode second = load(file, 0, 0);

        assertThat(second.get("duplicate_file").asBoolean()).isTrue();
        assertThat(postingsFor(id)).isEqualTo(before);
        assertThat(balance(available)).isEqualTo(100);
    }

    @Test
    void sameLineInADifferentFileIsIgnored() {
        String id = batchedDeposit(100);
        String other = batchedDeposit(7);
        String line = settled(id, "DEBIT", 100);
        load(results(line), 1, 0);

        load(results(line, settled(other, "DEBIT", 7)), 1, 1);

        assertThat(balance(available)).isEqualTo(107);
    }

    @Test
    void statementLinesAreStoredOnce() {
        String reference = UUID.randomUUID().toString();
        String line = reference + "-S,2026-01-05," + reference + ",100,ACH debit settled";
        String file = STATEMENT + "\n" + line + "\n";

        JsonNode first = json(internalPost("/internal/statements", INTERNAL_KEY, file));
        JsonNode second = json(internalPost("/internal/statements", INTERNAL_KEY, file));
        JsonNode third = json(internalPost("/internal/statements", INTERNAL_KEY, file + "\n"));

        assertThat(first.get("applied").asInt()).isEqualTo(1);
        assertThat(second.get("duplicate_file").asBoolean()).isTrue();
        assertThat(third.get("ignored").asInt()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM core.bank_file_line WHERE reference = ?")
                .param(reference).query(Integer.class).single()).isEqualTo(1);
    }

    // Refused files -------------------------------------------------------------------------

    @Test
    void oneBadLineRefusesTheWholeFile() {
        String id = batchedDeposit(100);
        String good = settled(id, "DEBIT", 100);
        String unknown = UUID.randomUUID().toString();
        String notBatched = submittedDeposit(5);

        assertRefused(results(good, settled(unknown, "DEBIT", 1)), 422, "unknown_reference");
        assertRefused(results(good, settled(notBatched, "DEBIT", 5)), 422, "unknown_reference");
        assertRefused(results(good, settled(id, "CREDIT", 100).replace("-S,", "-C,")), 422, "unknown_reference");
        assertRefused(results(settled(id, "DEBIT", 99)), 422, "result_mismatch");
        assertRefused(results(good, good.replace("-S,", "-S2,")), 409, "invalid_state_transition");
        assertRefused(results(good, "x,y"), 400, "validation_error");
        assertRefused("wrong,header\n", 400, "validation_error");

        assertThat(status("deposit", id)).isEqualTo("SUBMITTED");
        assertThat(balance(available)).isZero();
        // Nothing of the refused files was remembered: the good line still loads.
        load(results(good), 1, 0);
    }

    @Test
    void fileEndpointsNeedTheInternalKey() {
        assertThat(internalPost("/internal/ach/results", apiKey, RESULTS + "\n").status()).isEqualTo(401);
        assertThat(internalPost("/internal/statements", null, STATEMENT + "\n").status()).isEqualTo(401);
    }

    // Helpers -------------------------------------------------------------------------------

    private String batchedDeposit(long amount) {
        String id = submittedDeposit(amount);
        buildBatch("2026-01-05");
        return id;
    }

    private String batchedPayout(long amount) {
        creditMerchant(amount);
        String id = submittedPayout(amount);
        buildBatch("2026-01-05");
        return id;
    }

    private static String results(String... lines) {
        return RESULTS + "\n" + String.join("\n", lines) + "\n";
    }

    private static String settled(String id, String type, long amount) {
        return "%s-S,%s,%s,SETTLED,,2026-01-05,%d,USD".formatted(id, id, type, amount);
    }

    private static String returned(String id, String type, String code, long amount) {
        return "%s-R,%s,%s,RETURNED,%s,2026-01-07,%d,USD".formatted(id, id, type, code, amount);
    }

    private JsonNode load(String file, int applied, int ignored) {
        JsonNode body = json(internalPost("/internal/ach/results", INTERNAL_KEY, file));
        assertThat(body.get("applied").asInt()).as(body.toString()).isEqualTo(applied);
        assertThat(body.get("ignored").asInt()).as(body.toString()).isEqualTo(ignored);
        return body;
    }

    private void assertRefused(String file, int status, String code) {
        FileResponse r = internalPost("/internal/ach/results", INTERNAL_KEY, file);
        assertThat(r.status()).as(r.body()).isEqualTo(status);
        assertThat(JsonMapper.shared().readTree(r.body()).get("code").asString()).isEqualTo(code);
    }

    private static JsonNode json(FileResponse r) {
        assertThat(r.status()).as(r.body()).isEqualTo(200);
        return JsonMapper.shared().readTree(r.body());
    }

    private long pending() {
        return jdbc.sql("SELECT id FROM core.account WHERE code = 'CUSTOMER_PENDING' AND owner_id = ?::uuid")
                .param(customerId).query(Long.class).single();
    }

    private String status(String table, String id) {
        return jdbc.sql("SELECT status FROM core." + table + " WHERE id = ?::uuid")
                .param(id).query(String.class).single();
    }

    private String customerStatus() {
        return jdbc.sql("SELECT status FROM core.customer WHERE id = ?::uuid")
                .param(customerId).query(String.class).single();
    }
}
