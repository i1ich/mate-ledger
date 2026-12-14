package io.github.i1ich.mateledger.ach;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class TransferRepository {

    private final JdbcClient jdbc;

    TransferRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Deposit insertDeposit(UUID merchantId, UUID customerId, long amount, String currency, String accountNumber) {
        return jdbc.sql("""
                INSERT INTO core.deposit (id, merchant_id, customer_id, amount, currency, account_number, status)
                VALUES (?, ?, ?, ?, ?, ?, 'SUBMITTED')
                RETURNING *
                """)
                .params(UUID.randomUUID(), merchantId, customerId, amount, currency, accountNumber)
                .query(TransferRepository::deposit)
                .single();
    }

    Payout insertPayout(UUID merchantId, long amount, String currency, String accountNumber,
                        TransferStatus status, String rejectCode) {
        return jdbc.sql("""
                INSERT INTO core.payout (id, merchant_id, amount, currency, account_number, status, reject_code)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                RETURNING *
                """)
                .params(UUID.randomUUID(), merchantId, amount, currency, accountNumber, status.name(), rejectCode)
                .query(TransferRepository::payout)
                .single();
    }

    /** Locks the item. Only one that was sent to the bank can get an answer from it. */
    Optional<Deposit> findBatchedDepositForUpdate(UUID id) {
        return jdbc.sql("SELECT * FROM core.deposit WHERE id = ? AND batch_id IS NOT NULL FOR UPDATE")
                .param(id)
                .query(TransferRepository::deposit)
                .optional();
    }

    Optional<Payout> findBatchedPayoutForUpdate(UUID id) {
        return jdbc.sql("SELECT * FROM core.payout WHERE id = ? AND batch_id IS NOT NULL FOR UPDATE")
                .param(id)
                .query(TransferRepository::payout)
                .optional();
    }

    Deposit updateDeposit(UUID id, TransferStatus status, String returnCode) {
        return jdbc.sql("""
                UPDATE core.deposit SET status = ?, return_code = ?, updated_at = now() WHERE id = ?
                RETURNING *
                """)
                .params(status.name(), returnCode, id)
                .query(TransferRepository::deposit)
                .single();
    }

    Payout updatePayout(UUID id, TransferStatus status, String returnCode) {
        return jdbc.sql("""
                UPDATE core.payout SET status = ?, return_code = ?, updated_at = now() WHERE id = ?
                RETURNING *
                """)
                .params(status.name(), returnCode, id)
                .query(TransferRepository::payout)
                .single();
    }

    private static Deposit deposit(ResultSet rs, int row) throws SQLException {
        return new Deposit(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getObject("customer_id", UUID.class),
                rs.getLong("amount"),
                rs.getString("currency"),
                rs.getString("account_number"),
                TransferStatus.valueOf(rs.getString("status")),
                rs.getString("return_code"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }

    private static Payout payout(ResultSet rs, int row) throws SQLException {
        return new Payout(
                rs.getObject("id", UUID.class),
                rs.getObject("merchant_id", UUID.class),
                rs.getLong("amount"),
                rs.getString("currency"),
                rs.getString("account_number"),
                TransferStatus.valueOf(rs.getString("status")),
                rs.getString("reject_code"),
                rs.getString("return_code"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class));
    }
}
