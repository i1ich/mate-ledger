package io.github.i1ich.mateledger.recon;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Reads both sides of a reconciliation and owns core.recon_break. The ledger is only read. */
@Repository
class BreakRepository {

    private static final String COLUMNS = """
            id, business_date, type, reference, statement_line_id, statement_amount, ledger_entry_type,
            ledger_amount, status, resolution_reason, created_at, resolved_at""";

    private final JdbcClient jdbc;

    BreakRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Matcher.Line> statementLines(LocalDate date) {
        return jdbc.sql("""
                SELECT line_id, reference, amount FROM core.bank_file_line
                WHERE file_kind = 'STATEMENT' AND business_date = ?
                ORDER BY line_id
                """)
                .param(date)
                .query((rs, row) -> new Matcher.Line(rs.getString(1), rs.getString(2), rs.getLong(3)))
                .list();
    }

    /** An entry without a business date counts on the UTC date it was written. */
    List<Matcher.CashPosting> cashPostings(LocalDate date) {
        return jdbc.sql("""
                SELECT p.id, e.entry_type, e.reference, p.amount
                FROM core.posting p
                JOIN core.journal_entry e ON e.id = p.entry_id
                JOIN core.account a ON a.id = p.account_id
                WHERE a.code = 'BANK_CASH'
                  AND COALESCE(e.business_date, (e.created_at AT TIME ZONE 'UTC')::date) = ?
                ORDER BY p.id
                """)
                .param(date)
                .query((rs, row) -> new Matcher.CashPosting(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getLong(4)))
                .list();
    }

    /**
     * Stores the difference unless it is known already, and returns its id either way. A cleared
     * break that came back is opened again; a resolved one stays resolved.
     */
    UUID save(LocalDate date, Matcher.Difference d) {
        Matcher.Line line = d.line();
        Matcher.CashPosting posting = d.posting();
        return jdbc.sql("""
                INSERT INTO core.recon_break AS b (business_date, type, reference, statement_line_id,
                    statement_amount, posting_id, ledger_entry_type, ledger_amount)
                VALUES (:date, :type, :reference, :lineId, :statementAmount, :postingId, :entryType, :ledgerAmount)
                ON CONFLICT ON CONSTRAINT recon_break_key DO UPDATE SET
                    status = CASE WHEN b.status = 'CLEARED' THEN 'OPEN' ELSE b.status END,
                    resolution_reason = CASE WHEN b.status = 'CLEARED' THEN NULL ELSE b.resolution_reason END,
                    resolved_at = CASE WHEN b.status = 'CLEARED' THEN NULL ELSE b.resolved_at END
                RETURNING id
                """)
                .param("date", date)
                .param("type", d.type().name())
                .param("reference", d.reference())
                .param("lineId", line == null ? null : line.lineId(), Types.VARCHAR)
                .param("statementAmount", line == null ? null : line.amount(), Types.BIGINT)
                .param("postingId", posting == null ? null : posting.postingId(), Types.BIGINT)
                .param("entryType", posting == null ? null : posting.entryType(), Types.VARCHAR)
                .param("ledgerAmount", posting == null ? null : posting.amount(), Types.BIGINT)
                .query(UUID.class)
                .single();
    }

    /** Closes the open breaks of the date that the latest run did not find. */
    void clearAllBut(LocalDate date, List<UUID> found) {
        jdbc.sql("""
                UPDATE core.recon_break
                SET status = 'CLEARED', resolution_reason = 'not found by a later run', resolved_at = now()
                WHERE business_date = ? AND status = 'OPEN' AND id <> ALL (?)
                """)
                .params(date, found.toArray(UUID[]::new))
                .update();
    }

    int countOpen(LocalDate date) {
        return jdbc.sql("SELECT count(*) FROM core.recon_break WHERE business_date = ? AND status = 'OPEN'")
                .param(date).query(Integer.class).single();
    }

    /** Both filters are optional. */
    List<Break> list(LocalDate date, String status) {
        return jdbc.sql("SELECT " + COLUMNS + """
                 FROM core.recon_break
                WHERE (CAST(:date AS date) IS NULL OR business_date = :date)
                  AND (CAST(:status AS text) IS NULL OR status = :status)
                ORDER BY business_date, created_at, id
                """)
                .param("date", date, Types.DATE)
                .param("status", status, Types.VARCHAR)
                .query(BreakRepository::map)
                .list();
    }

    /** Empty if there is no open break with this id. */
    Optional<Break> resolve(UUID id, String reason) {
        return jdbc.sql("""
                UPDATE core.recon_break
                SET status = 'RESOLVED', resolution_reason = ?, resolved_at = now()
                WHERE id = ? AND status = 'OPEN'
                RETURNING\s""" + COLUMNS)
                .params(reason, id)
                .query(BreakRepository::map)
                .optional();
    }

    boolean exists(UUID id) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM core.recon_break WHERE id = ?)")
                .param(id).query(Boolean.class).single();
    }

    private static Break map(ResultSet rs, int row) throws SQLException {
        return new Break(rs.getObject("id", UUID.class), rs.getObject("business_date", LocalDate.class),
                BreakType.valueOf(rs.getString("type")), rs.getString("reference"),
                rs.getString("statement_line_id"), rs.getObject("statement_amount", Long.class),
                rs.getString("ledger_entry_type"), rs.getObject("ledger_amount", Long.class),
                rs.getString("status"), rs.getString("resolution_reason"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("resolved_at", OffsetDateTime.class));
    }
}
