package io.github.i1ich.mateledger.ach;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A payout as the API and outbox events show it. The account number is cut to its last 4 digits. */
record PayoutResponse(UUID id, UUID merchantId, long amount, String currency, String accountNumberLast4,
                      TransferStatus status, String rejectCode, String returnCode, OffsetDateTime createdAt,
                      OffsetDateTime updatedAt) {

    static PayoutResponse of(Payout p) {
        return new PayoutResponse(p.id(), p.merchantId(), p.amount(), p.currency(),
                DepositResponse.last4(p.accountNumber()), p.status(), p.rejectCode(), p.returnCode(),
                p.createdAt(), p.updatedAt());
    }
}
