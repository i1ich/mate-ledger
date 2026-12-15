package io.github.i1ich.mateledger.payments;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.i1ich.mateledger.support.ApiClient.Response;
import io.github.i1ich.mateledger.support.Concurrently;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Proof 3 of PLAN.md: two parallel payments cannot spend the same balance. */
class ConcurrentAuthorizationTest extends PaymentsTestBase {

    static final int ROUNDS = 5;
    static final int THREADS = 20;

    @Test
    void twentyParallelAuthorizationsOfTenAgainstOneHundred() throws Exception {
        for (int round = 1; round <= ROUNDS; round++) {
            newCustomer();
            seedWallet(100);
            List<String> ids = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                ids.add(createPayment(10).str("id"));
            }

            List<Callable<Response>> tasks = ids.stream()
                    .<Callable<Response>>map(id -> () -> action(id, "authorize"))
                    .toList();
            List<Response> results = Concurrently.run(tasks);

            Map<String, Long> byStatus = results.stream()
                    .peek(r -> assertThat(r.status()).as("%s", r.body()).isEqualTo(200))
                    .collect(Collectors.groupingBy(r -> r.str("status"), Collectors.counting()));
            assertThat(byStatus).as("round " + round)
                    .containsEntry("AUTHORIZED", 10L)
                    .containsEntry("DECLINED", 10L);
            assertThat(balance(available)).as("round " + round).isZero();
            assertThat(balance(held)).as("round " + round).isEqualTo(100);
        }
    }

    @Test
    void parallelCapturesOfOnePaymentCaptureOnce() throws Exception {
        String id = authorizedPayment(1_000, 1_000);

        List<Response> results = Concurrently.run(times(10, () -> action(id, "capture")));

        assertThat(statusCounts(results)).containsEntry(200, 1L).containsEntry(409, 9L);
        assertThat(balance(merchantPayable)).isEqualTo(980);
        assertThat(balance(held)).isZero();
    }

    @Test
    void parallelRefundsNeverExceedTheCapturedAmount() throws Exception {
        String id = authorizedPayment(1_000, 1_000);
        action(id, "capture");
        creditMerchant(1_000); // plenty, so only the refundable amount limits the refunds

        List<Response> results = Concurrently.run(times(10, () -> action(id, "refund", 200L)));

        assertThat(statusCounts(results)).containsEntry(200, 5L);
        assertThat(results).allSatisfy(r -> assertThat(r.status()).isIn(200, 409, 422));
        Response payment = api.get("/v1/payments/" + id, apiKey);
        assertThat(payment.str("status")).isEqualTo("REFUNDED");
        assertThat(payment.num("refunded_amount")).isEqualTo(1_000);
        assertThat(balance(available)).isEqualTo(1_000);
    }

    private void newCustomer() {
        Response customer = api.post("/v1/customers", apiKey, Map.of("name", "Round customer"));
        customerId = customer.str("id");
        available = customer.body().get("accounts").get("available").asLong();
        held = customer.body().get("accounts").get("held").asLong();
    }

    private static List<Callable<Response>> times(int n, Callable<Response> task) {
        List<Callable<Response>> tasks = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            tasks.add(task);
        }
        return tasks;
    }

    private static Map<Integer, Long> statusCounts(List<Response> results) {
        return results.stream().collect(Collectors.groupingBy(Response::status, Collectors.counting()));
    }

    /**
     * Different payments of one customer move money between the same accounts in opposite directions:
     * authorize AVAILABLE -> HELD, void and partial capture HELD -> AVAILABLE, refund PAYABLE -> AVAILABLE.
     */
    @Test
    void differentTransitionsOfOneCustomerDoNotDeadlock() throws Exception {
        seedWallet(1_000_000);
        creditMerchant(1_000_000);
        for (int round = 0; round < 5; round++) {
            List<Callable<Response>> tasks = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                String toAuthorize = createPayment(100).str("id");
                String toVoid = createPayment(100).str("id");
                String toCapture = createPayment(100).str("id");
                String toRefund = createPayment(100).str("id");
                for (String id : List.of(toVoid, toCapture, toRefund)) {
                    action(id, "authorize");
                }
                action(toRefund, "capture");
                tasks.add(() -> action(toAuthorize, "authorize"));
                tasks.add(() -> action(toVoid, "void"));
                tasks.add(() -> action(toCapture, "capture", 50L));
                tasks.add(() -> action(toRefund, "refund"));
            }

            assertThat(Concurrently.run(tasks)).extracting(Response::status).containsOnly(200);
        }
        // Per round: 5 authorized payments stay held, 5 captures of 50 are spent.
        assertThat(balance(held)).isEqualTo(5 * 5 * 100);
        assertThat(balance(available)).isEqualTo(1_000_000 - 5 * 5 * 100 - 5 * 5 * 50);
    }
}
