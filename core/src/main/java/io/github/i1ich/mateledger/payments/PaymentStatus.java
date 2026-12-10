package io.github.i1ich.mateledger.payments;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/** The payment state machine of PLAN.md section 6. */
public enum PaymentStatus {
    CREATED, AUTHORIZED, DECLINED, CAPTURED, VOIDED, PARTIALLY_REFUNDED, REFUNDED;

    private static final Map<PaymentStatus, Set<PaymentStatus>> ALLOWED = Map.of(
            CREATED, EnumSet.of(AUTHORIZED, DECLINED),
            AUTHORIZED, EnumSet.of(CAPTURED, VOIDED),
            CAPTURED, EnumSet.of(PARTIALLY_REFUNDED, REFUNDED),
            // A second partial refund keeps the payment in PARTIALLY_REFUNDED.
            PARTIALLY_REFUNDED, EnumSet.of(PARTIALLY_REFUNDED, REFUNDED),
            DECLINED, EnumSet.noneOf(PaymentStatus.class),
            VOIDED, EnumSet.noneOf(PaymentStatus.class),
            REFUNDED, EnumSet.noneOf(PaymentStatus.class));

    public boolean canMoveTo(PaymentStatus next) {
        return ALLOWED.get(this).contains(next);
    }
}
