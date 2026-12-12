package io.github.i1ich.mateledger.payments;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A payment as the API shows it, and as it is embedded in outbox events (snake_case JSON). */
record PaymentResponse(UUID id, UUID merchantId, UUID customerId, long amount, String currency,
                       String description, PaymentStatus status, String declineCode, long capturedAmount,
                       long refundedAmount, long feeAmount, OffsetDateTime createdAt, OffsetDateTime updatedAt) {

    static PaymentResponse of(Payment p) {
        return new PaymentResponse(p.id(), p.merchantId(), p.customerId(), p.amount(), p.currency(),
                p.description(), p.status(), p.declineCode(), p.capturedAmount(), p.refundedAmount(),
                p.feeAmount(), p.createdAt(), p.updatedAt());
    }
}
