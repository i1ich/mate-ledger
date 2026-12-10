package io.github.i1ich.mateledger.payments;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.i1ich.mateledger.support.ApiClient.Response;
import org.junit.jupiter.api.Test;

/** Every allowed transition of PLAN.md section 6, with the postings of section 5. */
class PaymentLifecycleTest extends PaymentsTestBase {

    @Test
    void createMovesNoMoney() {
        seedWallet(1_000);
        Response r = createPayment(300);

        assertThat(r.str("status")).isEqualTo("CREATED");
        assertThat(r.num("amount")).isEqualTo(300);
        assertThat(r.str("currency")).isEqualTo("USD");
        assertThat(balance(available)).isEqualTo(1_000);
        assertThat(entryTypesFor(r.str("id"))).isEmpty();
    }

    @Test
    void authorizeHoldsTheAmount() {
        String id = authorizedPayment(1_000, 300);

        assertThat(balance(available)).isEqualTo(700);
        assertThat(balance(held)).isEqualTo(300);
        assertThat(entryTypesFor(id)).containsExactly("PAYMENT_AUTHORIZED");
    }

    @Test
    void authorizeAboveAvailableBalanceIsDeclinedAndMovesNoMoney() {
        seedWallet(100);
        String id = createPayment(101).str("id");

        Response r = action(id, "authorize");

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.str("status")).isEqualTo("DECLINED");
        assertThat(r.str("decline_code")).isEqualTo("insufficient_funds");
        assertThat(balance(available)).isEqualTo(100);
        assertThat(entryTypesFor(id)).isEmpty();
        // The decline is committed, not rolled back.
        assertThat(api.get("/v1/payments/" + id, apiKey).str("status")).isEqualTo("DECLINED");
    }

    @Test
    void voidReleasesTheWholeHold() {
        String id = authorizedPayment(1_000, 300);

        Response r = action(id, "void");

        assertThat(r.str("status")).isEqualTo("VOIDED");
        assertThat(balance(available)).isEqualTo(1_000);
        assertThat(balance(held)).isZero();
        assertThat(entryTypesFor(id)).containsExactly("PAYMENT_AUTHORIZED", "PAYMENT_VOIDED");
    }

    @Test
    void fullCaptureSplitsIntoMerchantPayableAndFee() {
        long feeRevenueBefore = balance(platformAccount("FEE_REVENUE"));
        String id = authorizedPayment(1_000, 1_000);

        Response r = action(id, "capture");

        assertThat(r.str("status")).isEqualTo("CAPTURED");
        assertThat(r.num("captured_amount")).isEqualTo(1_000);
        assertThat(r.num("fee_amount")).isEqualTo(20);
        assertThat(balance(held)).isZero();
        assertThat(balance(available)).isZero();
        assertThat(balance(merchantPayable)).isEqualTo(980);
        assertThat(balance(platformAccount("FEE_REVENUE")) - feeRevenueBefore).isEqualTo(20);
        assertThat(entryTypesFor(id)).containsExactly("PAYMENT_AUTHORIZED", "PAYMENT_CAPTURED");
    }

    @Test
    void partialCaptureReleasesTheRestOfTheHold() {
        String id = authorizedPayment(1_000, 1_000);

        Response r = action(id, "capture", 600L);

        assertThat(r.str("status")).isEqualTo("CAPTURED");
        assertThat(r.num("captured_amount")).isEqualTo(600);
        assertThat(r.num("fee_amount")).isEqualTo(12);
        assertThat(balance(held)).isZero();
        assertThat(balance(available)).isEqualTo(400);
        assertThat(balance(merchantPayable)).isEqualTo(588);
        assertThat(entryTypesFor(id)).containsExactly(
                "PAYMENT_AUTHORIZED", "PAYMENT_CAPTURED", "PAYMENT_HOLD_RELEASED");
    }

    @Test
    void captureAboveAuthorizedAmountIsRejected() {
        String id = authorizedPayment(1_000, 500);

        Response r = action(id, "capture", 501L);

        assertThat(r.status()).isEqualTo(422);
        assertThat(r.code()).isEqualTo("amount_exceeds_authorized");
        assertThat(entryTypesFor(id)).containsExactly("PAYMENT_AUTHORIZED");
    }

    @Test
    void partialRefundThenFullRefund() {
        String id = authorizedPayment(1_000, 1_000);
        action(id, "capture");

        Response first = action(id, "refund", 300L);
        assertThat(first.str("status")).isEqualTo("PARTIALLY_REFUNDED");
        assertThat(first.num("refunded_amount")).isEqualTo(300);
        assertThat(balance(available)).isEqualTo(300);
        // The platform keeps its fee: the merchant returns the full refunded amount.
        assertThat(balance(merchantPayable)).isEqualTo(680);

        // 700 left to refund, but the merchant holds only 680: the 20 fee went to the platform.
        Response blocked = action(id, "refund");
        assertThat(blocked.status()).isEqualTo(409);
        assertThat(blocked.code()).isEqualTo("insufficient_merchant_balance");

        creditMerchant(20);
        Response second = action(id, "refund"); // no amount: the rest
        assertThat(second.str("status")).isEqualTo("REFUNDED");
        assertThat(second.num("refunded_amount")).isEqualTo(1_000);
        assertThat(balance(available)).isEqualTo(1_000);
        assertThat(balance(merchantPayable)).isZero();

        assertThat(entryTypesFor(id)).containsExactly(
                "PAYMENT_AUTHORIZED", "PAYMENT_CAPTURED", "PAYMENT_REFUNDED", "PAYMENT_REFUNDED");
    }

    @Test
    void fullRefundInOneStep() {
        String id = authorizedPayment(500, 500);
        action(id, "capture");
        creditMerchant(10); // covers the 2% fee kept by the platform

        Response r = action(id, "refund");

        assertThat(r.str("status")).isEqualTo("REFUNDED");
        assertThat(balance(available)).isEqualTo(500);
        assertThat(balance(merchantPayable)).isZero();
    }

    @Test
    void refundTotalCanNeverExceedCapturedAmount() {
        String id = authorizedPayment(1_000, 1_000);
        action(id, "capture", 400L);
        action(id, "refund", 300L);

        Response tooMuch = action(id, "refund", 101L);

        assertThat(tooMuch.status()).isEqualTo(422);
        assertThat(tooMuch.code()).isEqualTo("amount_exceeds_refundable");
        assertThat(api.get("/v1/payments/" + id, apiKey).num("refunded_amount")).isEqualTo(300);

        creditMerchant(8); // the fee on 400
        Response exact = action(id, "refund", 100L);
        assertThat(exact.str("status")).isEqualTo("REFUNDED");
    }

    @Test
    void refundNeedsMerchantFunds() {
        String id = authorizedPayment(1_000, 1_000);
        action(id, "capture");
        drainMerchant(980);

        Response r = action(id, "refund", 100L);

        assertThat(r.status()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("insufficient_merchant_balance");
        assertThat(balance(available)).isZero();
    }

    @Test
    void getReturnsTheCurrentState() {
        String id = authorizedPayment(1_000, 250);

        Response r = api.get("/v1/payments/" + id, apiKey);

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.str("id")).isEqualTo(id);
        assertThat(r.str("merchant_id")).isEqualTo(merchantId);
        assertThat(r.str("customer_id")).isEqualTo(customerId);
        assertThat(r.str("status")).isEqualTo("AUTHORIZED");
    }

    @Test
    void balanceEndpointShowsWalletInNaturalDirection() {
        seedWallet(1_234);

        Response r = api.get("/v1/accounts/" + available + "/balance", apiKey);

        assertThat(r.status()).isEqualTo(200);
        assertThat(r.num("amount")).isEqualTo(1_234);
        assertThat(r.str("code")).isEqualTo("CUSTOMER_AVAILABLE");
        assertThat(r.str("currency")).isEqualTo("USD");
    }
}
