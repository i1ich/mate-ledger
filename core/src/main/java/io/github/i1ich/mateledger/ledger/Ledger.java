package io.github.i1ich.mateledger.ledger;

import java.sql.Types;
import java.util.Arrays;
import java.util.List;
import java.util.stream.LongStream;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The only writer of journal entries and postings (PLAN.md section 4).
 *
 * <p>{@link #post} joins the caller's transaction, so a payment state change and its postings
 * commit or roll back together. The zero-sum and two-postings checks are deferred to COMMIT:
 * an unbalanced entry that slips past the Java check fails when the outermost transaction
 * commits, as a {@code DataIntegrityViolationException}.
 */
@Service
public class Ledger {

    private final JdbcClient jdbc;

    public Ledger(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Appends a balanced entry to the journal.
     *
     * @return the id of the new journal entry
     * @throws DuplicateEntryException if {@code (entryType, reference)} was already posted. On
     *         PostgreSQL the surrounding transaction is then aborted and must be rolled back.
     */
    @Transactional
    public long post(JournalEntry entry) {
        long entryId;
        try {
            entryId = jdbc.sql("""
                    INSERT INTO core.journal_entry (entry_type, reference, business_date)
                    VALUES (:entryType, :reference, :businessDate)
                    RETURNING id
                    """)
                    .param("entryType", entry.entryType())
                    .param("reference", entry.reference())
                    .param("businessDate", entry.businessDate(), Types.DATE)
                    .query(Long.class)
                    .single();
        } catch (DuplicateKeyException e) {
            throw new DuplicateEntryException(entry.entryType(), entry.reference(), e);
        }

        for (Posting p : entry.postings()) {
            jdbc.sql("""
                    INSERT INTO core.posting (entry_id, account_id, amount, currency)
                    VALUES (:entryId, :accountId, :amount, :currency)
                    """)
                    .param("entryId", entryId)
                    .param("accountId", p.accountId())
                    .param("amount", p.amount())
                    .param("currency", p.currency())
                    .update();
        }
        return entryId;
    }

    /**
     * Locks customer or merchant accounts until the current transaction ends. Call it before
     * reading the balance that a debit depends on: a parallel debit of the same account then
     * waits, and reads the balance only after this transaction has committed its postings.
     *
     * <p>Rows are locked in ascending id order whatever order the caller passes, so two
     * transactions locking the same accounts can never deadlock. Platform accounts such as
     * BANK_CASH and FEE_REVENUE are refused: every payment touches them, so locking them would
     * serialize the whole platform.
     *
     * <p>{@code FOR NO KEY UPDATE} excludes other debits just as {@code FOR UPDATE} does, but lets
     * credits through: inserting a posting takes a key-share lock on its account (foreign key), and
     * {@code FOR UPDATE} would block that. Authorize and void of one customer would then deadlock.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockAccounts(long... accountIds) {
        long[] ids = LongStream.of(accountIds).distinct().sorted().toArray();
        List<Long> locked = jdbc.sql("""
                SELECT id FROM core.account
                WHERE id = ANY(:ids) AND owner_type <> 'PLATFORM'
                ORDER BY id
                FOR NO KEY UPDATE
                """)
                .param("ids", LongStream.of(ids).boxed().toArray(Long[]::new))
                .query(Long.class)
                .list();
        if (locked.size() != ids.length) {
            throw new IllegalArgumentException(
                    "only existing customer and merchant accounts can be locked: " + Arrays.toString(ids));
        }
    }

    /**
     * Balance calculated from postings; there is no stored balance column (PLAN.md section 3).
     * Uses the caller's transaction if there is one, so it sees rows locked by the caller.
     */
    @Transactional(readOnly = true)
    public Balance balance(long accountId) {
        return jdbc.sql("""
                SELECT a.code,
                       a.currency,
                       a.type,
                       COALESCE((SELECT sum(p.amount) FROM core.posting p WHERE p.account_id = a.id), 0) AS total
                FROM core.account a
                WHERE a.id = :accountId
                """)
                .param("accountId", accountId)
                .query((rs, row) -> {
                    long debitPositive = rs.getLong("total");
                    long natural = "ASSET".equals(rs.getString("type")) ? debitPositive : -debitPositive;
                    return new Balance(accountId, rs.getString("code"), rs.getString("currency"), natural);
                })
                .optional()
                .orElseThrow(() -> new AccountNotFoundException(accountId));
    }
}
