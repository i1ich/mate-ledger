package io.github.i1ich.mateledger.payments;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A row of {@code core.payment}. Amounts are minor units. */
public record Payment(
        UUID id,
        UUID merchantId,
        UUID customerId,
        long amount,
        String currency,
        String description,
        PaymentStatus status,
        String declineCode,
        long capturedAmount,
        long feeAmount,
        long refundedAmount,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    long refundable() {
        return capturedAmount - refundedAmount;
    }
}
