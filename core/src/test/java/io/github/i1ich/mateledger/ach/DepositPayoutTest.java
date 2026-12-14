package io.github.i1ich.mateledger.ach;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.i1ich.mateledger.support.ApiClient.Response;
import io.github.i1ich.mateledger.support.Concurrently;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;

class DepositPayoutTest extends AchTestBase {

    @Test
    void depositSubmittedMovesReceivableIntoPending() {
        String id = submittedDeposit(100);

        assertThat(postingsFor(id)).containsExactly(
                "DEPOSIT_SUBMITTED ACH_RECEIVABLE 100",
                "DEPOSIT_SUBMITTED CUSTOMER_PENDING -100");
        assertThat(balance(available)).isZero();
        assertThat(eventTypesFor(id)).containsExactly("deposit.submitted");
    }

    @Test
    void payoutSubmittedMovesPayableIntoTransit() {
        creditMerchant(100);
        String id = submittedPayout(98);

        assertThat(postingsFor(id)).containsExactly(
                "PAYOUT_SUBMITTED MERCHANT_PAYABLE 98",
                "PAYOUT_SUBMITTED PAYOUT_IN_TRANSIT -98");
        assertThat(balance(merchantPayable)).isEqualTo(2);
        assertThat(eventTypesFor(id)).containsExactly("payout.submitted");
    }

    @Test
    void payoutAboveBalanceIsRejectedAndCommitted() {
        creditMerchant(50);

        Response r = payout(51, "9876543200");

        assertThat(r.status()).isEqualTo(201);
        assertThat(r.str("status")).isEqualTo("REJECTED");
        assertThat(r.str("reject_code")).isEqualTo("insufficient_funds");
        assertThat(postingsFor(r.str("id"))).isEmpty();
        assertThat(balance(merchantPayable)).isEqualTo(50);
        assertThat(eventTypesFor(r.str("id"))).containsExactly("payout.rejected");
    }

    @Test
    void parallelPayoutsCannotSpendTheSameBalance() throws Exception {
        creditMerchant(100);
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tasks.add(() -> payout(10, "9876543200").str("status"));
        }

        List<String> statuses = Concurrently.run(tasks);

        assertThat(statuses).filteredOn("SUBMITTED"::equals).hasSize(10);
        assertThat(statuses).filteredOn("REJECTED"::equals).hasSize(10);
        assertThat(balance(merchantPayable)).isZero();
    }

    @Test
    void retriedDepositWithTheSameKeyPostsOnce() {
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("customer_id", customerId, "amount", 100, "currency", "USD",
                "account_number", "1234567800");

        Response first = api.post("/v1/deposits", apiKey, key, body);
        Response second = api.post("/v1/deposits", apiKey, key, body);

        assertThat(second.str("id")).isEqualTo(first.str("id"));
        assertThat(postingsFor(first.str("id"))).hasSize(2);
    }

    @Test
    void responsesAndEventsNeverCarryTheFullAccountNumber() {
        Response r = deposit(100, "1234567800");

        assertThat(r.str("account_number_last4")).isEqualTo("7800");
        assertThat(r.body().toString()).doesNotContain("1234567800");
        assertThat(jdbc.sql("SELECT payload::text FROM core.outbox_event WHERE aggregate_id = ?")
                .param(r.str("id")).query(String.class).single()).doesNotContain("1234567800");
    }

    @Test
    void invalidRequestsPostNothing() {
        assertThat(deposit(100, "12ab").status()).isEqualTo(400);
        assertThat(deposit(0, "1234567800").status()).isEqualTo(400);
        assertThat(api.post("/v1/deposits", apiKey, Map.of("customer_id", UUID.randomUUID(), "amount", 1,
                "currency", "USD", "account_number", "1234567800")).status()).isEqualTo(404);
        assertThat(api.post("/v1/payouts", apiKey, Map.of("amount", 1, "currency", "EUR",
                "account_number", "1234567800")).code()).isEqualTo("unsupported_currency");
    }

    @Test
    void batchHoldsEveryUnbatchedItemExactlyOnce() {
        String depositId = submittedDeposit(100);
        creditMerchant(100);
        String payoutId = submittedPayout(98);
        String rejectedId = payout(1000, "9876543200").str("id");

        FileResponse first = buildBatch("2026-01-05");
        FileResponse second = buildBatch("2026-01-05");

        assertThat(first.body()).startsWith("line_id,type,reference,account_number,amount,currency\n");
        assertThat(first.body().lines()).filteredOn(l -> l.contains(depositId))
                .singleElement().asString().matches("\\d+,DEBIT," + depositId + ",1234567800,100,USD");
        assertThat(first.body().lines()).filteredOn(l -> l.contains(payoutId))
                .singleElement().asString().matches("\\d+,CREDIT," + payoutId + ",9876543200,98,USD");
        assertThat(first.body()).doesNotContain(rejectedId);
        assertThat(second.body()).doesNotContain(depositId).doesNotContain(payoutId);
    }

    @Test
    void aBuiltBatchCanBeDownloadedAgain() {
        submittedDeposit(100);
        FileResponse built = buildBatch("2026-01-05");

        var again = org.springframework.web.client.RestClient.create("http://localhost:" + port).get()
                .uri("/internal/ach/batches/" + built.batchId())
                .header("Authorization", "Bearer " + INTERNAL_KEY)
                .retrieve().body(String.class);

        assertThat(again).isEqualTo(built.body());
    }

    @Test
    void internalEndpointsNeedTheInternalKey() {
        String path = "/internal/ach/batches?date=2026-01-05";

        assertThat(internalPost(path, null, null).status()).isEqualTo(401);
        assertThat(internalPost(path, apiKey, null).status()).isEqualTo(401);
        assertThat(internalPost(path, "wrong", null).status()).isEqualTo(401);
    }
}
