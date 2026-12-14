package io.github.i1ich.mateledger.payments;

import static io.github.i1ich.mateledger.payments.PaymentStatus.AUTHORIZED;
import static io.github.i1ich.mateledger.payments.PaymentStatus.CAPTURED;
import static io.github.i1ich.mateledger.payments.PaymentStatus.DECLINED;
import static io.github.i1ich.mateledger.payments.PaymentStatus.PARTIALLY_REFUNDED;
import static io.github.i1ich.mateledger.payments.PaymentStatus.REFUNDED;
import static io.github.i1ich.mateledger.payments.PaymentStatus.VOIDED;

import io.github.i1ich.mateledger.ledger.Accounts;
import io.github.i1ich.mateledger.ledger.CustomerAccounts;
import io.github.i1ich.mateledger.ledger.JournalEntry;
import io.github.i1ich.mateledger.ledger.Ledger;
import io.github.i1ich.mateledger.ledger.Posting;
import io.github.i1ich.mateledger.ops.Metrics;
import io.github.i1ich.mateledger.outbox.Outbox;
import io.github.i1ich.mateledger.parties.CustomerDirectory;
import io.github.i1ich.mateledger.web.ApiException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Payment lifecycle. Each method is one transaction: the state change and its journal entries
 * commit together or not at all. Postings follow PLAN.md section 5.
 *
 * <p>Lock order, the same in every transition: first the payment row, then the accounts that are
 * debited (ascending id, inside {@link Ledger#lockAccounts}), then read balances, then post.
 * One fixed order means no deadlocks; locking before reading means no overspending.
 *
 * <p>Every state change also writes exactly one outbox event, last, in the same transaction
 * (see {@link #emit}): the event exists if and only if the change committed.
 */
@Service
public class PaymentService {

    static final String SUPPORTED_CURRENCY = "USD";

    private final PaymentRepository payments;
    private final CustomerDirectory customers;
    private final Accounts accounts;
    private final Ledger ledger;
    private final FeePolicy fees;
    private final Outbox outbox;
    private final Metrics metrics;

    PaymentService(PaymentRepository payments, CustomerDirectory customers, Accounts accounts, Ledger ledger,
                   FeePolicy fees, Outbox outbox, Metrics metrics) {
        this.payments = payments;
        this.customers = customers;
        this.accounts = accounts;
        this.ledger = ledger;
        this.fees = fees;
        this.outbox = outbox;
        this.metrics = metrics;
    }

    @Transactional
    public Payment create(UUID merchantId, UUID customerId, long amount, String currency, String description) {
        if (!SUPPORTED_CURRENCY.equals(currency)) {
            throw ApiException.unprocessable("unsupported_currency", "only USD is supported, got " + currency);
        }
        if (customers.statusFor(customerId, merchantId).isEmpty()) {
            throw ApiException.notFound("customer");
        }
        return emit("payment.created", payments.insert(merchantId, customerId, amount, currency, description));
    }

    @Transactional(readOnly = true)
    public Payment get(UUID merchantId, UUID paymentId) {
        return load(merchantId, paymentId);
    }

    /**
     * CREATED -> AUTHORIZED, or DECLINED when the wallet cannot cover the amount. A decline is a
     * normal result: it is committed and returned, not thrown.
     */
    @Transactional
    public Payment authorize(UUID merchantId, UUID paymentId) {
        Payment p = lockPayment(merchantId, paymentId);
        requireTransition(p, AUTHORIZED, "authorize");
        CustomerAccounts wallet = accounts.customerAccounts(p.customerId(), p.currency());
        ledger.lockAccounts(wallet.available());

        if (customers.statusFor(p.customerId(), merchantId).orElseThrow() == CustomerDirectory.Status.RESTRICTED) {
            return decline(p, "customer_restricted");
        }
        if (ledger.balance(wallet.available()).amount() < p.amount()) {
            return decline(p, "insufficient_funds");
        }

        ledger.post(new JournalEntry("PAYMENT_AUTHORIZED", p.id().toString(), List.of(
                Posting.debit(wallet.available(), p.amount(), p.currency()),
                Posting.credit(wallet.held(), p.amount(), p.currency()))));
        return emit("payment.authorized", payments.update(withStatus(p, AUTHORIZED), p.status()));
    }

    /** AUTHORIZED -> CAPTURED. A partial capture releases the rest of the hold in the same transaction. */
    @Transactional
    public Payment capture(UUID merchantId, UUID paymentId, Long requestedAmount) {
        Payment p = lockPayment(merchantId, paymentId);
        requireTransition(p, CAPTURED, "capture");
        long capture = requestedAmount == null ? p.amount() : requestedAmount;
        if (capture > p.amount()) {
            throw ApiException.unprocessable("amount_exceeds_authorized",
                    "capture of %d exceeds the authorized %d".formatted(capture, p.amount()));
        }
        long fee = fees.feeFor(capture);
        CustomerAccounts wallet = accounts.customerAccounts(p.customerId(), p.currency());
        ledger.lockAccounts(wallet.held());

        List<Posting> postings = new ArrayList<>();
        postings.add(Posting.debit(wallet.held(), capture, p.currency()));
        postings.add(Posting.credit(accounts.merchantPayable(p.merchantId(), p.currency()), capture - fee, p.currency()));
        if (fee > 0) {
            postings.add(Posting.credit(accounts.platform("FEE_REVENUE", p.currency()), fee, p.currency()));
        }
        ledger.post(new JournalEntry("PAYMENT_CAPTURED", p.id().toString(), postings));

        long release = p.amount() - capture;
        if (release > 0) {
            ledger.post(new JournalEntry("PAYMENT_HOLD_RELEASED", p.id().toString(), List.of(
                    Posting.debit(wallet.held(), release, p.currency()),
                    Posting.credit(wallet.available(), release, p.currency()))));
        }

        Payment next = new Payment(p.id(), p.merchantId(), p.customerId(), p.amount(), p.currency(), p.description(),
                CAPTURED, null, capture, fee, 0, p.createdAt(), p.updatedAt());
        return emit("payment.captured", payments.update(next, p.status()));
    }

    /** AUTHORIZED -> VOIDED: the whole hold goes back to the wallet. */
    @Transactional
    public Payment voidPayment(UUID merchantId, UUID paymentId) {
        Payment p = lockPayment(merchantId, paymentId);
        requireTransition(p, VOIDED, "void");
        CustomerAccounts wallet = accounts.customerAccounts(p.customerId(), p.currency());
        ledger.lockAccounts(wallet.held());

        ledger.post(new JournalEntry("PAYMENT_VOIDED", p.id().toString(), List.of(
                Posting.debit(wallet.held(), p.amount(), p.currency()),
                Posting.credit(wallet.available(), p.amount(), p.currency()))));
        return emit("payment.voided", payments.update(withStatus(p, VOIDED), p.status()));
    }

    /**
     * CAPTURED or PARTIALLY_REFUNDED -> PARTIALLY_REFUNDED or REFUNDED. The merchant returns the
     * full amount; the platform keeps its fee.
     */
    @Transactional
    public Payment refund(UUID merchantId, UUID paymentId, Long requestedAmount) {
        Payment p = lockPayment(merchantId, paymentId);
        long refund = requestedAmount == null ? p.refundable() : requestedAmount;
        PaymentStatus next = refund == p.refundable() ? REFUNDED : PARTIALLY_REFUNDED;
        requireTransition(p, next, "refund");
        if (refund > p.refundable()) {
            throw ApiException.unprocessable("amount_exceeds_refundable",
                    "refund of %d exceeds the refundable %d".formatted(refund, p.refundable()));
        }
        long payable = accounts.merchantPayable(p.merchantId(), p.currency());
        ledger.lockAccounts(payable);
        if (ledger.balance(payable).amount() < refund) {
            throw ApiException.conflict("insufficient_merchant_balance",
                    "merchant balance does not cover a refund of " + refund);
        }

        UUID refundId = payments.insertRefund(p.id(), refund);
        CustomerAccounts wallet = accounts.customerAccounts(p.customerId(), p.currency());
        ledger.post(new JournalEntry("PAYMENT_REFUNDED", refundId.toString(), List.of(
                Posting.debit(payable, refund, p.currency()),
                Posting.credit(wallet.available(), refund, p.currency()))));

        Payment updated = new Payment(p.id(), p.merchantId(), p.customerId(), p.amount(), p.currency(),
                p.description(), next, null, p.capturedAmount(), p.feeAmount(), p.refundedAmount() + refund,
                p.createdAt(), p.updatedAt());
        Payment saved = payments.update(updated, p.status());
        metrics.paymentReached(saved.status().name());
        outbox.publish(saved.merchantId(), "payment", saved.id().toString(), "payment.refunded", Map.of(
                "payment", PaymentResponse.of(saved),
                "refund", Map.of("id", refundId, "amount", refund)));
        return saved;
    }

    private Payment load(UUID merchantId, UUID paymentId) {
        return payments.find(merchantId, paymentId).orElseThrow(() -> ApiException.notFound("payment"));
    }

    private Payment lockPayment(UUID merchantId, UUID paymentId) {
        return payments.findForUpdate(merchantId, paymentId).orElseThrow(() -> ApiException.notFound("payment"));
    }

    private Payment decline(Payment p, String declineCode) {
        Payment declined = new Payment(p.id(), p.merchantId(), p.customerId(), p.amount(), p.currency(),
                p.description(), DECLINED, declineCode, 0, 0, 0, p.createdAt(), p.updatedAt());
        return emit("payment.declined", payments.update(declined, p.status()));
    }

    /** Writes the event for a state change that was just saved; returns the payment for chaining. */
    private Payment emit(String eventType, Payment saved) {
        metrics.paymentReached(saved.status().name());
        outbox.publish(saved.merchantId(), "payment", saved.id().toString(), eventType, Map.of("payment", PaymentResponse.of(saved)));
        return saved;
    }

    private static Payment withStatus(Payment p, PaymentStatus status) {
        return new Payment(p.id(), p.merchantId(), p.customerId(), p.amount(), p.currency(), p.description(),
                status, p.declineCode(), p.capturedAmount(), p.feeAmount(), p.refundedAmount(), p.createdAt(),
                p.updatedAt());
    }

    private static void requireTransition(Payment p, PaymentStatus next, String action) {
        if (!p.status().canMoveTo(next)) {
            throw ApiException.conflict("invalid_state_transition",
                    "cannot %s a payment in status %s".formatted(action, p.status()));
        }
    }
}
