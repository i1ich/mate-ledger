package io.github.i1ich.mateledger.ledger;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A balanced set of postings for one business event.
 *
 * <p>{@code (entryType, reference)} identifies the event, for example
 * {@code ("PAYMENT_AUTHORIZED", "<payment id>")}. The database rejects a second entry with the
 * same pair, so the same event can never move money twice.
 *
 * <p>The constructor checks the balance early to give a clear error. PostgreSQL checks it
 * again at commit and remains the source of truth.
 *
 * <p>{@code businessDate} is the bank's date of the event, for entries that come from a bank file;
 * null otherwise. Reconciliation matches cash by it.
 */
public record JournalEntry(String entryType, String reference, List<Posting> postings, LocalDate businessDate) {

    public JournalEntry(String entryType, String reference, List<Posting> postings) {
        this(entryType, reference, postings, null);
    }

    public JournalEntry {
        if (entryType == null || entryType.isBlank()) {
            throw new IllegalArgumentException("entryType is required");
        }
        if (reference == null || reference.isBlank()) {
            throw new IllegalArgumentException("reference is required");
        }
        postings = List.copyOf(postings);
        if (postings.size() < 2) {
            throw new IllegalArgumentException("a journal entry needs at least two postings");
        }
        Map<String, Long> sums = new HashMap<>();
        for (Posting p : postings) {
            sums.merge(p.currency(), p.amount(), Math::addExact);
        }
        sums.forEach((currency, sum) -> {
            if (sum != 0) {
                throw new IllegalArgumentException(
                        "entry %s/%s does not balance: %s sums to %d".formatted(entryType, reference, currency, sum));
            }
        });
    }
}
