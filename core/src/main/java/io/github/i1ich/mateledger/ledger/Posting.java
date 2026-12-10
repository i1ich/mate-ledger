package io.github.i1ich.mateledger.ledger;

import java.util.regex.Pattern;

/**
 * One line of a journal entry: a signed amount in minor units on one account.
 * Debit is positive, credit is negative (PLAN.md section 5).
 */
public record Posting(long accountId, long amount, String currency) {

    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    public Posting {
        if (amount == 0) {
            throw new IllegalArgumentException("posting amount must not be zero");
        }
        if (currency == null || !CURRENCY.matcher(currency).matches()) {
            throw new IllegalArgumentException("currency must be an ISO 4217 code, got " + currency);
        }
    }

    /** Debit {@code amount} (positive, minor units). */
    public static Posting debit(long accountId, long amount, String currency) {
        return new Posting(accountId, requirePositive(amount), currency);
    }

    /** Credit {@code amount} (positive, minor units); stored as a negative amount. */
    public static Posting credit(long accountId, long amount, String currency) {
        return new Posting(accountId, -requirePositive(amount), currency);
    }

    private static long requirePositive(long amount) {
        if (amount <= 0) {
            throw new IllegalArgumentException("amount must be positive, the side gives the sign; got " + amount);
        }
        return amount;
    }
}
