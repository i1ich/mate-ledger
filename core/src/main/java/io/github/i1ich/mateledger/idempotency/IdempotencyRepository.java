package io.github.i1ich.mateledger.idempotency;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class IdempotencyRepository {

    record Stored(byte[] requestHash, Integer responseStatus, String responseBody) {
    }

    private final JdbcClient jdbc;

    IdempotencyRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Claims the key. If another transaction holds the same key, this call blocks on the unique
     * index until that transaction commits (then returns false) or rolls back (then returns true).
     */
    boolean tryClaim(UUID merchantId, String key, byte[] requestHash) {
        return jdbc.sql("""
                INSERT INTO core.idempotency_key (merchant_id, key, request_hash)
                VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING
                """).params(merchantId, key, requestHash).update() == 1;
    }

    Optional<Stored> find(UUID merchantId, String key) {
        return jdbc.sql("""
                SELECT request_hash, response_status, response_body::text
                FROM core.idempotency_key WHERE merchant_id = ? AND key = ?
                """).params(merchantId, key)
                .query((rs, i) -> new Stored(rs.getBytes(1), (Integer) rs.getObject(2), rs.getString(3)))
                .optional();
    }

    void complete(UUID merchantId, String key, int status, String body) {
        jdbc.sql("""
                UPDATE core.idempotency_key
                SET response_status = ?, response_body = CAST(? AS jsonb)
                WHERE merchant_id = ? AND key = ?
                """).params(status, body, merchantId, key).update();
    }
}
