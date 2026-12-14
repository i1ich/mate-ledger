package io.github.i1ich.mateledger.ach;

/**
 * State of a deposit or payout.
 *
 * <pre>
 * SUBMITTED -> SETTLED -> RETURNED   (a late return)
 * SUBMITTED -> RETURNED              (returned before settlement)
 * REJECTED                           (payouts only: the balance did not cover it, final)
 * </pre>
 */
enum TransferStatus {
    SUBMITTED, REJECTED, SETTLED, RETURNED
}
