package io.github.i1ich.mateledger.ledger;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.postgresql.util.PSQLException;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Raw SQL helpers for ledger tests. They bypass {@code Ledger} on purpose, to test the database rules. */
final class LedgerTestSupport {

    private LedgerTestSupport() {
    }

    /** Creates a fresh customer account so tests never share balances. */
    static long newCustomerAccount(JdbcClient jdbc, String code, String currency) {
        return jdbc.sql("""
                INSERT INTO core.account (code, type, owner_type, owner_id, currency)
                VALUES (:code, 'LIABILITY', 'CUSTOMER', :owner, :currency)
                RETURNING id
                """)
                .param("code", code)
                .param("owner", UUID.randomUUID())
                .param("currency", currency)
                .query(Long.class)
                .single();
    }

    /** Platform accounts are unique per code and currency, so get the existing one or create it. */
    static long platformAccount(JdbcClient jdbc, String code, String type, String currency) {
        jdbc.sql("""
                INSERT INTO core.account (code, type, owner_type, owner_id, currency)
                VALUES (:code, :type, 'PLATFORM', NULL, :currency)
                ON CONFLICT ON CONSTRAINT account_code_owner_currency_key DO NOTHING
                """)
                .param("code", code).param("type", type).param("currency", currency)
                .update();
        return jdbc.sql("SELECT id FROM core.account WHERE code = ? AND owner_type = 'PLATFORM' AND currency = ?")
                .params(code, currency)
                .query(Long.class)
                .single();
    }

    /** Proof 1 of PLAN.md: across the whole journal, every currency sums to zero. */
    static void assertWholeJournalBalances(JdbcClient jdbc) {
        var unbalanced = jdbc.sql("""
                SELECT currency || ' ' || sum(amount) FROM core.posting
                GROUP BY currency HAVING sum(amount) <> 0
                """).query(String.class).list();
        assertThat(unbalanced).as("currencies whose postings do not sum to zero").isEmpty();
    }

    static long insertEntry(JdbcClient jdbc, String entryType, String reference) {
        return jdbc.sql("INSERT INTO core.journal_entry (entry_type, reference) VALUES (?, ?) RETURNING id")
                .params(entryType, reference)
                .query(Long.class)
                .single();
    }

    static void insertPosting(JdbcClient jdbc, long entryId, long accountId, long amount, String currency) {
        jdbc.sql("INSERT INTO core.posting (entry_id, account_id, amount, currency) VALUES (?, ?, ?, ?)")
                .params(entryId, accountId, amount, currency)
                .update();
    }

    static String uniqueReference() {
        return "test-" + UUID.randomUUID();
    }

    /** Asserts that PostgreSQL itself raised the error, naming the given constraint. */
    static void assertRejectedByConstraint(Throwable thrown, String constraint) {
        Throwable root = NestedExceptionUtils.getMostSpecificCause(thrown);
        assertThat(root).as("error must come from PostgreSQL").isInstanceOf(PSQLException.class);
        var serverError = ((PSQLException) root).getServerErrorMessage();
        assertThat(serverError).isNotNull();
        assertThat(serverError.getConstraint()).isEqualTo(constraint);
    }
}
