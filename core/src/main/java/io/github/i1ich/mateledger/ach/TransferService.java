package io.github.i1ich.mateledger.ach;

import io.github.i1ich.mateledger.ledger.Accounts;
import io.github.i1ich.mateledger.ledger.CustomerAccounts;
import io.github.i1ich.mateledger.ledger.JournalEntry;
import io.github.i1ich.mateledger.ledger.Ledger;
import io.github.i1ich.mateledger.ledger.Posting;
import io.github.i1ich.mateledger.outbox.Outbox;
import io.github.i1ich.mateledger.parties.CustomerDirectory;
import io.github.i1ich.mateledger.web.ApiException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Submits deposits and payouts. What the bank answers is applied by the file loader. */
@Service
class TransferService {

    private static final String SUPPORTED_CURRENCY = "USD";

    private final TransferRepository transfers;
    private final CustomerDirectory customers;
    private final Accounts accounts;
    private final Ledger ledger;
    private final Outbox outbox;

    TransferService(TransferRepository transfers, CustomerDirectory customers, Accounts accounts, Ledger ledger,
                    Outbox outbox) {
        this.transfers = transfers;
        this.customers = customers;
        this.accounts = accounts;
        this.ledger = ledger;
        this.outbox = outbox;
    }

    /** A restricted customer may still deposit: it is how a negative wallet gets paid back. */
    @Transactional
    public Deposit deposit(UUID merchantId, UUID customerId, long amount, String currency, String accountNumber) {
        requireSupported(currency);
        if (customers.statusFor(customerId, merchantId).isEmpty()) {
            throw ApiException.notFound("customer");
        }
        Deposit d = transfers.insertDeposit(merchantId, customerId, amount, currency, accountNumber);
        CustomerAccounts wallet = accounts.customerAccounts(customerId, currency);
        ledger.post(new JournalEntry("DEPOSIT_SUBMITTED", d.id().toString(), List.of(
                Posting.debit(accounts.platform("ACH_RECEIVABLE", currency), amount, currency),
                Posting.credit(wallet.pending(), amount, currency))));
        outbox.publish(merchantId, "deposit", d.id().toString(), "deposit.submitted",
                Map.of("deposit", DepositResponse.of(d)));
        return d;
    }

    /**
     * Moves the amount out of MERCHANT_PAYABLE at once, so it cannot be spent twice. A payout the
     * balance does not cover is REJECTED: a committed result, not an error.
     */
    @Transactional
    public Payout payout(UUID merchantId, long amount, String currency, String accountNumber) {
        requireSupported(currency);
        long payable = accounts.merchantPayable(merchantId, currency);
        ledger.lockAccounts(payable);
        boolean covered = ledger.balance(payable).amount() >= amount;

        Payout p = transfers.insertPayout(merchantId, amount, currency, accountNumber,
                covered ? TransferStatus.SUBMITTED : TransferStatus.REJECTED,
                covered ? null : "insufficient_funds");
        if (covered) {
            ledger.post(new JournalEntry("PAYOUT_SUBMITTED", p.id().toString(), List.of(
                    Posting.debit(payable, amount, currency),
                    Posting.credit(accounts.platform("PAYOUT_IN_TRANSIT", currency), amount, currency))));
        }
        outbox.publish(merchantId, "payout", p.id().toString(), covered ? "payout.submitted" : "payout.rejected",
                Map.of("payout", PayoutResponse.of(p)));
        return p;
    }

    private static void requireSupported(String currency) {
        if (!SUPPORTED_CURRENCY.equals(currency)) {
            throw ApiException.unprocessable("unsupported_currency", "only USD is supported, got " + currency);
        }
    }
}
