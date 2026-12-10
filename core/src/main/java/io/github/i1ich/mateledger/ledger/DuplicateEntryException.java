package io.github.i1ich.mateledger.ledger;

/** The business event {@code (entryType, reference)} has already been posted. */
public class DuplicateEntryException extends RuntimeException {

    private final String entryType;
    private final String reference;

    public DuplicateEntryException(String entryType, String reference, Throwable cause) {
        super("journal entry %s/%s already exists".formatted(entryType, reference), cause);
        this.entryType = entryType;
        this.reference = reference;
    }

    public String entryType() {
        return entryType;
    }

    public String reference() {
        return reference;
    }
}
