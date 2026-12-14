package io.github.i1ich.mateledger.parties;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class CustomerDirectory {

    public enum Status { ACTIVE, RESTRICTED }

    private final JdbcClient jdbc;

    public CustomerDirectory(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Status of the customer if it belongs to the merchant; empty otherwise. */
    public Optional<Status> statusFor(UUID customerId, UUID merchantId) {
        return jdbc.sql("SELECT status FROM core.customer WHERE id = ? AND merchant_id = ?")
                .params(customerId, merchantId)
                .query(String.class)
                .optional()
                .map(Status::valueOf);
    }

    /** For a wallet that a late ACH return pushed below zero: authorizations are declined. */
    public void restrict(UUID customerId) {
        jdbc.sql("UPDATE core.customer SET status = 'RESTRICTED' WHERE id = ?").param(customerId).update();
    }

    OffsetDateTime insert(UUID id, UUID merchantId, String name) {
        return jdbc.sql("INSERT INTO core.customer (id, merchant_id, name) VALUES (?, ?, ?) RETURNING created_at")
                .params(id, merchantId, name)
                .query(OffsetDateTime.class)
                .single();
    }
}
