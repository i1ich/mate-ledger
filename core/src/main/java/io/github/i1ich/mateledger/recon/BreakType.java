package io.github.i1ich.mateledger.recon;

enum BreakType {
    /** The ledger has a cash movement that the statement does not. */
    MISSING_IN_BANK,
    /** The statement has a line that no cash posting explains. */
    MISSING_IN_LEDGER,
    /** Both know the event, with different amounts. */
    AMOUNT_MISMATCH,
    /** The statement reports the same money twice. */
    DUPLICATE
}
