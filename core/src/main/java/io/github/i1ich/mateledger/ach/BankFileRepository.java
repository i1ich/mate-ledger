package io.github.i1ich.mateledger.ach;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class BankFileRepository {

    enum Kind { RESULTS, STATEMENT }

    private final JdbcClient jdbc;

    BankFileRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Loads run one at a time until the transaction ends. A file locks items and accounts line by
     * line, so two files at once could each hold what the other needs next.
     */
    public void lockLoading() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('core.bank_file'))").query((rs, row) -> 0).single();
    }

    /** Empty if a file with exactly these bytes was loaded before. */
    Optional<UUID> register(Kind kind, byte[] content) {
        return jdbc.sql("""
                INSERT INTO core.bank_file (file_kind, sha256) VALUES (?, ?)
                ON CONFLICT (sha256) DO NOTHING
                RETURNING id
                """)
                .params(kind.name(), sha256(content))
                .query(UUID.class)
                .optional();
    }

    /** False if a line with this id was already loaded from another file of this kind. */
    boolean add(UUID fileId, BankCsv.ResultLine line) {
        return jdbc.sql("""
                INSERT INTO core.bank_file_line
                    (file_kind, line_id, file_id, reference, business_date, amount, outcome, return_code)
                VALUES ('RESULTS', ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """)
                .params(line.lineId(), fileId, line.reference().toString(), line.date(), line.amount(),
                        line.outcome().name(), line.returnCode())
                .update() == 1;
    }

    boolean add(UUID fileId, BankCsv.StatementLine line) {
        return jdbc.sql("""
                INSERT INTO core.bank_file_line
                    (file_kind, line_id, file_id, reference, business_date, amount, description)
                VALUES ('STATEMENT', ?, ?, ?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """)
                .params(line.lineId(), fileId, line.reference(), line.date(), line.amount(), line.description())
                .update() == 1;
    }

    private static byte[] sha256(byte[] content) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(content);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }
}
