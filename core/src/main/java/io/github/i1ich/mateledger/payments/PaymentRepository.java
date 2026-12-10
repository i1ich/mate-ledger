package io.github.i1ich.mateledger.payments;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class PaymentRepository {

    private final JdbcClient jdbc;

    PaymentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Payment insert(UUID merchantId, UUID customerId, long amount, String currency, String description) {
        return jdbc.sql("""
                INSERT INTO core.payment (id, merchant_id, customer_id, amount, currency, description, status)
                VALUES (:id, :merchantId, :customerId, :amount, :currency, :description, 'CREATED')
                RETURNING *
                """)
                .param("id", UUID.randomUUID())
                .param("merchantId", merchantId)
                .param("customerId", customerId)
                .param("amount", amount)
                .param("currency", currency)
                .param("description", description)
                .query(PaymentRepository::map)
                .single();
    }

    /** Only the owning merchant sees a payment; anyone else gets empty, which the API turns into 404. */
    Optional<Payment> find(UUID merchantId, UUID paymentId) {
        return jdbc.sql("SELECT * FROM core.payment WHERE id = ? AND merchant_id = ?")
                .params(paymentId, merchantId)
                .query(PaymentRepository::map)
                .optional();
    }

    /**
     * Same as {@link #find}, and locks the payment row until the transaction ends, so two
     * transitions of one payment (say, two parallel captures) run one after the other.
     */
    Optional<Payment> findForUpdate(UUID merchantId, UUID paymentId) {
        return jdbc.sql("SELECT * FROM core.payment WHERE id = ? AND merchant_id = ? FOR UPDATE")
                .params(paymentId, merchantId)
                .query(PaymentRepository::map)
                .optional();
    }

    /**
     * Writes the new state. {@code WHERE status = :from} is a safety net: if the row changed since
     * it was read, nothing is updated and the caller fails instead of overwriting.
     */
    Payment update(Payment p, PaymentStatus from) {
        return jdbc.sql("""
                UPDATE core.payment
                SET status = :status, decline_code = :declineCode, captured_amount = :captured,
                    fee_amount = :fee, refunded_amount = :refunded, updated_at = now()
                WHERE id = :id AND status = :from
                RETURNING *
                """)
                .param("status", p.status().name())
                .param("declineCode", p.declineCode())
                .param("captured", p.capturedAmount())
                .param("fee", p.feeAmount())
                .param("refunded", p.refundedAmount())
                .param("id", p.id())
                .param("from", from.name())
                .query(PaymentRepository::map)
                .optional()
                .orElseThrow(() -> new IllegalStateException("payment " + p.id() + " changed concurrently"));
    }

    UUID insertRefund(UUID paymentId, long amount) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO core.payment_refund (id, payment_id, amount) VALUES (?, ?, ?)")
                .params(id, paymentId, amount)
                .update();
        return id;
    }

    private static Payment map(ResultSet rs, int row) throws SQLException {
        return new Payment(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getLong("amount"),
                rs.getString("currency"),
                rs.getString("description"),
                PaymentStatus.valueOf(rs.getString("status")),
                rs.getString("decline_code"),
                rs.getLong("captured_amount"),
                rs.getLong("fee_amount"),
                rs.getLong("refunded_amount"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
