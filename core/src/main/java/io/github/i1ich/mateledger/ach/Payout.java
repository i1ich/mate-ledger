package io.github.i1ich.mateledger.ach;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A row of {@code core.payout}: a merchant withdrawal by ACH credit. */
record Payout(UUID id, UUID merchantId, long amount, String currency, String accountNumber, TransferStatus status,
              String rejectCode, String returnCode, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
}
