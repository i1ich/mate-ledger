package io.github.i1ich.mateledger.ledger;

/**
 * Balance of one account in its natural direction, in minor units.
 *
 * <p>Postings are stored debit-positive. Assets are debit-normal, so their balance is
 * {@code SUM(amount)}. Liabilities and revenue are credit-normal, so their balance is
 * {@code -SUM(amount)}: a customer wallet holding 100 shows 100, and a wallet that went
 * below zero shows a negative number.
 */
public record Balance(long accountId, String code, String currency, long amount) {
}
