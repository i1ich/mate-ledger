package io.github.i1ich.mateledger.ach;

import io.github.i1ich.mateledger.web.ApiException;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** The CSV file of items to send to the bank. */
@Service
class Batches {

    static final String HEADER = "line_id,type,reference,account_number,amount,currency\n";

    record Batch(UUID id, String csv) {
    }

    private final JdbcClient jdbc;

    Batches(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Puts every item that is in no batch yet into a new one. The assignment and the file come from
     * one transaction, and {@code WHERE batch_id IS NULL} is rechecked after a row lock wait, so
     * two builds at once never take the same item.
     */
    @Transactional
    public Batch build(LocalDate businessDate) {
        UUID id = jdbc.sql("INSERT INTO core.ach_batch (business_date) VALUES (?) RETURNING id")
                .param(businessDate)
                .query(UUID.class)
                .single();
        jdbc.sql("""
                UPDATE core.deposit SET batch_id = ?, line_no = nextval('core.ach_line_no_seq'), updated_at = now()
                WHERE batch_id IS NULL AND status = 'SUBMITTED'
                """).param(id).update();
        jdbc.sql("""
                UPDATE core.payout SET batch_id = ?, line_no = nextval('core.ach_line_no_seq'), updated_at = now()
                WHERE batch_id IS NULL AND status = 'SUBMITTED'
                """).param(id).update();
        return new Batch(id, csv(id));
    }

    /** The same file again, for when the response of {@link #build} was lost. */
    @Transactional(readOnly = true)
    public Batch get(UUID id) {
        boolean exists = jdbc.sql("SELECT EXISTS (SELECT 1 FROM core.ach_batch WHERE id = ?)")
                .param(id).query(Boolean.class).single();
        if (!exists) {
            throw ApiException.notFound("batch");
        }
        return new Batch(id, csv(id));
    }

    /** A deposit debits the customer's bank account; a payout credits the merchant's. */
    private String csv(UUID batchId) {
        StringBuilder csv = new StringBuilder(HEADER);
        jdbc.sql("""
                SELECT concat_ws(',', line_no, type, id, account_number, amount, currency)
                FROM (
                    SELECT line_no, 'DEBIT' AS type, id, account_number, amount, currency
                    FROM core.deposit WHERE batch_id = :batchId
                    UNION ALL
                    SELECT line_no, 'CREDIT', id, account_number, amount, currency
                    FROM core.payout WHERE batch_id = :batchId
                ) items
                ORDER BY line_no
                """)
                .param("batchId", batchId)
                .query(String.class)
                .list()
                .forEach(line -> csv.append(line).append('\n'));
        return csv.toString();
    }
}
