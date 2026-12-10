package io.github.i1ich.mateledger.ledger;

import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.assertRejectedByConstraint;
import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.assertWholeJournalBalances;
import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.insertEntry;
import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.insertPosting;
import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.newCustomerAccount;
import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.uniqueReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.i1ich.mateledger.PostgresTestcontainer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Proves that PostgreSQL, not Java, rejects broken journal data.
 *
 * <p>Every test commits for real through {@link TransactionTemplate}. The zero-sum and
 * two-postings checks are deferred constraint triggers: they run at COMMIT, so a test that
 * rolls back (for example a {@code @Transactional} test) would never reach them.
 */
@SpringBootTest
@Import(PostgresTestcontainer.class)
class LedgerConstraintsTest {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    long alice;
    long bob;

    @BeforeEach
    void freshAccounts() {
        alice = newCustomerAccount(jdbc, "CUSTOMER_AVAILABLE", "USD");
        bob = newCustomerAccount(jdbc, "CUSTOMER_AVAILABLE", "USD");
    }

    @AfterEach
    void journalStillBalances() {
        assertWholeJournalBalances(jdbc);
    }

    @Test
    void balancedEntryCommits() {
        String ref = uniqueReference();
        tx.executeWithoutResult(s -> {
            long entry = insertEntry(jdbc, "TEST", ref);
            insertPosting(jdbc, entry, alice, 100, "USD");
            insertPosting(jdbc, entry, bob, -100, "USD");
        });

        assertThat(countPostingsFor(ref)).isEqualTo(2);
    }

    @Test
    void unbalancedEntryIsRejectedAtCommitAndNothingIsStored() {
        String ref = uniqueReference();
        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(s -> {
            long entry = insertEntry(jdbc, "TEST", ref);
            insertPosting(jdbc, entry, alice, 100, "USD");
            insertPosting(jdbc, entry, bob, -90, "USD");
        }));

        assertRejectedByConstraint(thrown, "journal_entry_zero_sum");
        assertThat(entryExists(ref)).isFalse();
    }

    @Test
    void entryMustBalancePerCurrency() {
        long aliceEur = newCustomerAccount(jdbc, "CUSTOMER_AVAILABLE", "EUR");
        String ref = uniqueReference();
        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(s -> {
            long entry = insertEntry(jdbc, "TEST", ref);
            insertPosting(jdbc, entry, alice, 100, "USD");
            insertPosting(jdbc, entry, aliceEur, -100, "EUR");
        }));

        assertRejectedByConstraint(thrown, "journal_entry_zero_sum");
    }

    @Test
    void entryWithSinglePostingIsRejected() {
        String ref = uniqueReference();
        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(s -> {
            long entry = insertEntry(jdbc, "TEST", ref);
            insertPosting(jdbc, entry, alice, 100, "USD");
        }));

        // Fails the zero-sum check as well; either rule is enough to stop it.
        assertThat(thrown).isNotNull();
        assertThat(entryExists(ref)).isFalse();
    }

    @Test
    void entryWithoutPostingsIsRejected() {
        String ref = uniqueReference();
        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(s -> insertEntry(jdbc, "TEST", ref)));

        assertRejectedByConstraint(thrown, "journal_entry_min_two_postings");
        assertThat(entryExists(ref)).isFalse();
    }

    @Test
    void duplicateEntryTypeAndReferenceIsRejected() {
        String ref = uniqueReference();
        postBalanced(ref);

        Throwable thrown = catchThrowable(() -> postBalanced(ref));

        assertRejectedByConstraint(thrown, "journal_entry_type_reference_key");
    }

    @Test
    void sameReferenceWithDifferentEntryTypeIsAllowed() {
        String ref = uniqueReference();
        postBalanced(ref);

        tx.executeWithoutResult(s -> {
            long entry = insertEntry(jdbc, "OTHER", ref);
            insertPosting(jdbc, entry, alice, 5, "USD");
            insertPosting(jdbc, entry, bob, -5, "USD");
        });
    }

    @Test
    void postingUpdateIsRejected() {
        String ref = uniqueReference();
        postBalanced(ref);

        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(s -> jdbc.sql("""
                UPDATE core.posting SET amount = amount * 2
                WHERE entry_id = (SELECT id FROM core.journal_entry WHERE reference = ?)
                """).param(ref).update()));

        assertRejectedByConstraint(thrown, "journal_append_only");
    }

    @Test
    void journalEntryUpdateIsRejected() {
        String ref = uniqueReference();
        postBalanced(ref);

        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(s -> jdbc
                .sql("UPDATE core.journal_entry SET reference = 'changed' WHERE reference = ?")
                .param(ref)
                .update()));

        assertRejectedByConstraint(thrown, "journal_append_only");
    }

    @Test
    void postingDeleteIsRejected() {
        String ref = uniqueReference();
        postBalanced(ref);

        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(s -> jdbc.sql("""
                DELETE FROM core.posting
                WHERE entry_id = (SELECT id FROM core.journal_entry WHERE reference = ?)
                """).param(ref).update()));

        assertRejectedByConstraint(thrown, "journal_append_only");
        assertThat(countPostingsFor(ref)).isEqualTo(2);
    }

    @Test
    void journalEntryDeleteIsRejected() {
        String ref = uniqueReference();
        postBalanced(ref);

        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(s -> jdbc
                .sql("DELETE FROM core.journal_entry WHERE reference = ?")
                .param(ref)
                .update()));

        assertRejectedByConstraint(thrown, "journal_append_only");
    }

    @Test
    void truncateIsRejected() {
        Throwable postings = catchThrowable(() -> tx.executeWithoutResult(
                s -> jdbc.sql("TRUNCATE core.posting").update()));
        Throwable entries = catchThrowable(() -> tx.executeWithoutResult(
                s -> jdbc.sql("TRUNCATE core.journal_entry CASCADE").update()));

        assertRejectedByConstraint(postings, "journal_append_only");
        assertRejectedByConstraint(entries, "journal_append_only");
    }

    @Test
    void zeroAmountPostingIsRejected() {
        String ref = uniqueReference();
        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(s -> {
            long entry = insertEntry(jdbc, "TEST", ref);
            insertPosting(jdbc, entry, alice, 0, "USD");
            insertPosting(jdbc, entry, bob, 0, "USD");
        }));

        assertRejectedByConstraint(thrown, "posting_amount_not_zero");
    }

    @Test
    void postingCurrencyMustMatchAccountCurrency() {
        String ref = uniqueReference();
        Throwable thrown = catchThrowable(() -> tx.executeWithoutResult(s -> {
            long entry = insertEntry(jdbc, "TEST", ref);
            insertPosting(jdbc, entry, alice, 100, "EUR");
            insertPosting(jdbc, entry, bob, -100, "EUR");
        }));

        assertRejectedByConstraint(thrown, "posting_account_currency_fkey");
    }

    private void postBalanced(String ref) {
        tx.executeWithoutResult(s -> {
            long entry = insertEntry(jdbc, "TEST", ref);
            insertPosting(jdbc, entry, alice, 10, "USD");
            insertPosting(jdbc, entry, bob, -10, "USD");
        });
    }

    private boolean entryExists(String ref) {
        return jdbc.sql("SELECT count(*) FROM core.journal_entry WHERE reference = ?")
                .param(ref).query(Long.class).single() > 0;
    }

    private long countPostingsFor(String ref) {
        return jdbc.sql("""
                SELECT count(*) FROM core.posting p
                JOIN core.journal_entry e ON e.id = p.entry_id
                WHERE e.reference = ?
                """).param(ref).query(Long.class).single();
    }
}
