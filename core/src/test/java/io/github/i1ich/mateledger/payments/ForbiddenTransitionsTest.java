package io.github.i1ich.mateledger.payments;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.i1ich.mateledger.support.ApiClient.Response;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Every action that the PLAN.md section 6 diagram does not allow returns 409 and posts nothing. */
class ForbiddenTransitionsTest extends PaymentsTestBase {

    @ParameterizedTest(name = "{1} from {0} -> 409")
    @CsvSource({
            "CREATED,            capture",
            "CREATED,            void",
            "CREATED,            refund",
            "AUTHORIZED,         authorize",
            "AUTHORIZED,         refund",
            "DECLINED,           authorize",
            "DECLINED,           capture",
            "DECLINED,           void",
            "DECLINED,           refund",
            "CAPTURED,           authorize",
            "CAPTURED,           capture",
            "CAPTURED,           void",
            "VOIDED,             authorize",
            "VOIDED,             capture",
            "VOIDED,             void",
            "VOIDED,             refund",
            "PARTIALLY_REFUNDED, authorize",
            "PARTIALLY_REFUNDED, capture",
            "PARTIALLY_REFUNDED, void",
            "REFUNDED,           authorize",
            "REFUNDED,           capture",
            "REFUNDED,           void",
            "REFUNDED,           refund",
    })
    void forbiddenActionIsRejectedAndPostsNothing(String state, String action) {
        String id = paymentIn(state);
        List<String> entriesBefore = entryTypesFor(id);
        long availableBefore = balance(available);

        Response r = action(id, action);

        assertThat(r.status()).as(r.body().toString()).isEqualTo(409);
        assertThat(r.code()).isEqualTo("invalid_state_transition");
        assertThat(entryTypesFor(id)).isEqualTo(entriesBefore);
        assertThat(balance(available)).isEqualTo(availableBefore);
        assertThat(api.get("/v1/payments/" + id, apiKey).str("status")).isEqualTo(state);
    }

    private String paymentIn(String state) {
        seedWallet(1_000);
        String id = createPayment(state.equals("DECLINED") ? 5_000 : 400).str("id");
        switch (state) {
            case "CREATED" -> { }
            case "DECLINED", "AUTHORIZED" -> action(id, "authorize");
            case "VOIDED" -> {
                action(id, "authorize");
                action(id, "void");
            }
            case "CAPTURED" -> {
                action(id, "authorize");
                action(id, "capture");
            }
            case "PARTIALLY_REFUNDED" -> {
                action(id, "authorize");
                action(id, "capture");
                action(id, "refund", 100L);
            }
            case "REFUNDED" -> {
                action(id, "authorize");
                action(id, "capture");
                creditMerchant(8); // the fee on 400, kept by the platform
                action(id, "refund");
            }
            default -> throw new IllegalArgumentException(state);
        }
        assertThat(api.get("/v1/payments/" + id, apiKey).str("status")).isEqualTo(state);
        return id;
    }
}
