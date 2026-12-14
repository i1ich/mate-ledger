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
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Applies one line of a results file: new status, journal entries (PLAN.md section 5), one event. */
@Component
class BankResults {

    private final TransferRepository transfers;
    private final CustomerDirectory customers;
    private final Accounts accounts;
    private final Ledger ledger;
    private final Outbox outbox;

    BankResults(TransferRepository transfers, CustomerDirectory customers, Accounts accounts, Ledger ledger,
                Outbox outbox) {
        this.transfers = transfers;
        this.customers = customers;
        this.accounts = accounts;
        this.ledger = ledger;
        this.outbox = outbox;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void apply(BankCsv.ResultLine line) {
        switch (line.type()) {
            case DEBIT -> deposit(line);
            case CREDIT -> payout(line);
        }
    }

    private void deposit(BankCsv.ResultLine line) {
        Deposit d = transfers.findBatchedDepositForUpdate(line.reference()).orElseThrow(() -> unknown(line));
        requireSameMoney(line, d.amount(), d.currency());
        boolean late = requireTransition(line, d.status());

        CustomerAccounts wallet = accounts.customerAccounts(d.customerId(), d.currency());
        long receivable = accounts.platform("ACH_RECEIVABLE", d.currency());
        long cash = accounts.platform("BANK_CASH", d.currency());
        if (line.outcome() == BankCsv.Outcome.SETTLED) {
            ledger.lockAccounts(wallet.pending());
            post("DEPOSIT_SETTLED_CASH", d.id(), cash, receivable, d.amount(), d.currency());
            post("DEPOSIT_FUNDS_RELEASED", d.id(), wallet.pending(), wallet.available(), d.amount(), d.currency());
        } else if (!late) {
            ledger.lockAccounts(wallet.pending());
            post("DEPOSIT_RETURNED", d.id(), wallet.pending(), receivable, d.amount(), d.currency());
        } else {
            // The one debit that may overdraw a wallet: the bank has already taken the money back.
            ledger.lockAccounts(wallet.available());
            post("DEPOSIT_RETURNED_AFTER_SETTLEMENT", d.id(), wallet.available(), cash, d.amount(), d.currency());
            if (ledger.balance(wallet.available()).amount() < 0) {
                customers.restrict(d.customerId());
            }
        }

        Deposit saved = transfers.updateDeposit(d.id(), next(line), line.returnCode());
        outbox.publish(saved.merchantId(), "deposit", saved.id().toString(), event("deposit", line),
                Map.of("deposit", DepositResponse.of(saved)));
    }

    private void payout(BankCsv.ResultLine line) {
        Payout p = transfers.findBatchedPayoutForUpdate(line.reference()).orElseThrow(() -> unknown(line));
        requireSameMoney(line, p.amount(), p.currency());
        boolean late = requireTransition(line, p.status());

        long inTransit = accounts.platform("PAYOUT_IN_TRANSIT", p.currency());
        long cash = accounts.platform("BANK_CASH", p.currency());
        long payable = accounts.merchantPayable(p.merchantId(), p.currency());
        if (line.outcome() == BankCsv.Outcome.SETTLED) {
            post("PAYOUT_SETTLED", p.id(), inTransit, cash, p.amount(), p.currency());
        } else if (!late) {
            post("PAYOUT_RETURNED", p.id(), inTransit, payable, p.amount(), p.currency());
        } else {
            post("PAYOUT_RETURNED_AFTER_SETTLEMENT", p.id(), cash, payable, p.amount(), p.currency());
        }

        Payout saved = transfers.updatePayout(p.id(), next(line), line.returnCode());
        outbox.publish(saved.merchantId(), "payout", saved.id().toString(), event("payout", line),
                Map.of("payout", PayoutResponse.of(saved)));
    }

    private void post(String entryType, Object reference, long debit, long credit, long amount, String currency) {
        ledger.post(new JournalEntry(entryType, reference.toString(), List.of(
                Posting.debit(debit, amount, currency), Posting.credit(credit, amount, currency))));
    }

    /** Returns true for a return that comes after settlement. */
    private static boolean requireTransition(BankCsv.ResultLine line, TransferStatus current) {
        boolean allowed = current == TransferStatus.SUBMITTED
                || current == TransferStatus.SETTLED && line.outcome() == BankCsv.Outcome.RETURNED;
        if (!allowed) {
            throw ApiException.conflict("invalid_state_transition", "line %s: %s is %s and cannot become %s"
                    .formatted(line.lineId(), line.reference(), current, next(line)));
        }
        return current == TransferStatus.SETTLED;
    }

    private static void requireSameMoney(BankCsv.ResultLine line, long amount, String currency) {
        if (line.amount() != amount || !line.currency().equals(currency)) {
            throw ApiException.unprocessable("result_mismatch", "line %s: %d %s does not match %d %s of %s"
                    .formatted(line.lineId(), line.amount(), line.currency(), amount, currency, line.reference()));
        }
    }

    private static ApiException unknown(BankCsv.ResultLine line) {
        return ApiException.unprocessable("unknown_reference",
                "line %s: no batched %s item %s".formatted(line.lineId(), line.type(), line.reference()));
    }

    private static TransferStatus next(BankCsv.ResultLine line) {
        return line.outcome() == BankCsv.Outcome.SETTLED ? TransferStatus.SETTLED : TransferStatus.RETURNED;
    }

    private static String event(String aggregate, BankCsv.ResultLine line) {
        return aggregate + (line.outcome() == BankCsv.Outcome.SETTLED ? ".settled" : ".returned");
    }
}
