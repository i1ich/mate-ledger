package io.github.i1ich.mateledger.ach;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A deposit as the API and outbox events show it. The account number is cut to its last 4 digits. */
record DepositResponse(UUID id, UUID merchantId, UUID customerId, long amount, String currency,
                       String accountNumberLast4, TransferStatus status, String returnCode,
                       OffsetDateTime createdAt, OffsetDateTime updatedAt) {

    static DepositResponse of(Deposit d) {
        return new DepositResponse(d.id(), d.merchantId(), d.customerId(), d.amount(), d.currency(),
                last4(d.accountNumber()), d.status(), d.returnCode(), d.createdAt(), d.updatedAt());
    }

    static String last4(String accountNumber) {
        return accountNumber.substring(accountNumber.length() - 4);
    }
}
