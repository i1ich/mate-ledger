package io.github.i1ich.mateledger.ledger;

/** The three wallet accounts every customer has (PLAN.md section 5). */
public record CustomerAccounts(long pending, long available, long held) {
}
