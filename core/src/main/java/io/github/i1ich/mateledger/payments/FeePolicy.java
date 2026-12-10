package io.github.i1ich.mateledger.payments;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Platform fee on capture: {@code mate.fees.capture-bps} basis points of the captured amount,
 * rounded half-up to whole minor units. 200 bps = 2%: 10.00 -> 0.20, 0.25 -> 0.01, 0.24 -> 0.00.
 */
@Component
public class FeePolicy {

    private final long captureBps;

    public FeePolicy(@Value("${mate.fees.capture-bps}") long captureBps) {
        if (captureBps < 0 || captureBps > 10_000) {
            throw new IllegalArgumentException("capture fee must be 0..10000 bps, got " + captureBps);
        }
        this.captureBps = captureBps;
    }

    public long feeFor(long capturedAmount) {
        // Integer arithmetic only: +5000 before dividing by 10000 rounds half-up.
        return Math.floorDiv(Math.addExact(Math.multiplyExact(capturedAmount, captureBps), 5_000), 10_000);
    }
}
