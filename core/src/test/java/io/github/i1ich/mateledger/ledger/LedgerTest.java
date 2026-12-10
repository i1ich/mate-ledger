package io.github.i1ich.mateledger.ledger;

import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.assertWholeJournalBalances;
import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.newCustomerAccount;
import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.platformAccount;
import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.uniqueReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.i1ich.mateledger.PostgresTestcontainer;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@Import(PostgresTestcontainer.class)
class LedgerTest {

    @Autowired
    Ledger ledger;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    TransactionTemplate tx;

    long bankCash;
    long customerAvailable;
    long customerHeld;

    @BeforeEach
    void accounts() {
        bankCash = platformAccount(jdbc, "BANK_CASH", "ASSET", "USD");
        customerAvailable = newCustomerAccount(jdbc, "CUSTOMER_AVAILABLE", "USD");
        customerHeld = newCustomerAccount(jdbc, "CUSTOMER_HELD", "USD");
    }

    @AfterEach
    void journalStillBalances() {
        assertWholeJournalBalances(jdbc);
    }

    @Test
    void balanceOfAccountWithoutPostingsIsZero() {
        assertThat(ledger.balance(customerAvailable).amount()).isZero();
    }

    @Test
    void postingMovesBothBalancesInTheirNaturalDirection() {
        long cashBefore = ledger.balance(bankCash).amount();

        // Seed a wallet: debit BANK_CASH (asset grows), credit CUSTOMER_AVAILABLE (liability grows).
        ledger.post(new JournalEntry("TEST_SEED", uniqueReference(), List.of(
                Posting.debit(bankCash, 100, "USD"),
                Posting.credit(customerAvailable, 100, "USD"))));

        assertThat(ledger.balance(bankCash).amount()).isEqualTo(cashBefore + 100);
        assertThat(ledger.balance(customerAvailable).amount()).isEqualTo(100);
    }

    @Test
    void movingMoneyBetweenLiabilitiesKeepsTotalAndShiftsBalance() {
        seed(customerAvailable, 100);

        // Authorize 30: debit AVAILABLE, credit HELD (PLAN.md section 5).
        ledger.post(new JournalEntry("TEST_HOLD", uniqueReference(), List.of(
                Posting.debit(customerAvailable, 30, "USD"),
                Posting.credit(customerHeld, 30, "USD"))));

        assertThat(ledger.balance(customerAvailable).amount()).isEqualTo(70);
        assertThat(ledger.balance(customerHeld).amount()).isEqualTo(30);
    }

    @Test
    void balanceReportsAccountCurrency() {
        Balance balance = ledger.balance(customerAvailable);
        assertThat(balance.accountId()).isEqualTo(customerAvailable);
        assertThat(balance.currency()).isEqualTo("USD");
    }

    @Test
    void postReturnsTheStoredEntryId() {
        String ref = uniqueReference();
        long entryId = seed(customerAvailable, 5, ref);

        Long stored = jdbc.sql("SELECT id FROM core.journal_entry WHERE entry_type = 'TEST_SEED' AND reference = ?")
                .param(ref).query(Long.class).single();
        assertThat(entryId).isEqualTo(stored);
    }

    @Test
    void duplicateReferenceIsRejectedWithTypedExceptionAndMovesNoMoney() {
        String ref = uniqueReference();
        seed(customerAvailable, 100, ref);

        assertThatThrownBy(() -> seed(customerAvailable, 100, ref))
                .isInstanceOf(DuplicateEntryException.class)
                .hasMessageContaining(ref);

        assertThat(ledger.balance(customerAvailable).amount()).isEqualTo(100);
    }

    @Test
    void postJoinsTheCallersTransaction() {
        tx.executeWithoutResult(status -> {
            seed(customerAvailable, 100);
            status.setRollbackOnly();
        });

        assertThat(ledger.balance(customerAvailable).amount()).isZero();
    }

    @Test
    void unknownAccountHasNoBalance() {
        assertThatThrownBy(() -> ledger.balance(Long.MAX_VALUE)).isInstanceOf(AccountNotFoundException.class);
    }

    @Test
    void unbalancedEntryIsRejectedBeforeReachingTheDatabase() {
        assertThatThrownBy(() -> new JournalEntry("TEST", uniqueReference(), List.of(
                Posting.debit(bankCash, 100, "USD"),
                Posting.credit(customerAvailable, 90, "USD"))))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("does not balance");
    }

    @Test
    void entryNeedsTwoPostingsAndNonZeroAmounts() {
        assertThatThrownBy(() -> new JournalEntry("TEST", uniqueReference(), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Posting.debit(bankCash, 0, "USD"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Posting.debit(bankCash, -5, "USD"))
                .as("debit/credit take a positive amount; the sign comes from the side")
                .isInstanceOf(IllegalArgumentException.class);
    }

    private long seed(long account, long amount) {
        return seed(account, amount, uniqueReference());
    }

    private long seed(long account, long amount, String ref) {
        return ledger.post(new JournalEntry("TEST_SEED", ref, List.of(
                Posting.debit(bankCash, amount, "USD"),
                Posting.credit(account, amount, "USD"))));
    }
}
