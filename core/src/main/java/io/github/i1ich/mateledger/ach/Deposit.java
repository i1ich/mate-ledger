package io.github.i1ich.mateledger.ach;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A row of {@code core.deposit}: a wallet top-up by ACH debit. */
record Deposit(UUID id, UUID merchantId, UUID customerId, long amount, String currency, String accountNumber,
               TransferStatus status, String returnCode, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
}
