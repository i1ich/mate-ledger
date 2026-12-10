package io.github.i1ich.mateledger.payments;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FeePolicyTest {

    @ParameterizedTest(name = "{1} bps of {0} = {2}")
    @CsvSource({
            "1000, 200, 20",
            "100,  200, 2",
            "25,   200, 1",   // 0.50 rounds half-up to 1
            "24,   200, 0",   // 0.48 rounds down
            "1,    200, 0",
            "999,  200, 20",  // 19.98
            "1000, 0,   0",
    })
    void feeIsBasisPointsRoundedHalfUp(long amount, long bps, long expected) {
        assertThat(new FeePolicy(bps).feeFor(amount)).isEqualTo(expected);
    }
}
