package io.github.i1ich.mateledger.recon;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A stored difference. {@code status}: OPEN, RESOLVED (by a person, with a reason) or CLEARED (a
 * later run no longer found it).
 */
record Break(UUID id, LocalDate businessDate, BreakType type, String reference, String statementLineId,
             Long statementAmount, String ledgerEntryType, Long ledgerAmount, String status,
             String resolutionReason, OffsetDateTime createdAt, OffsetDateTime resolvedAt) {
}
