package io.github.i1ich.mateledger.ledger;

import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.newCustomerAccount;
import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.platformAccount;
import static io.github.i1ich.mateledger.ledger.LedgerTestSupport.uniqueReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.i1ich.mateledger.IntegrationTest;
import io.github.i1ich.mateledger.support.Concurrently;
import java.util.List;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

class AccountLockingTest extends IntegrationTest {

    @Autowired
    Ledger ledger;

    @Autowired
    TransactionTemplate tx;

    @Test
    void oppositeOrderTransfersDoNotDeadlock() throws Exception {
        long a = newCustomerAccount(jdbc, "CUSTOMER_AVAILABLE", "USD");
        long b = newCustomerAccount(jdbc, "CUSTOMER_AVAILABLE", "USD");
        seed(a, 1_000);
        seed(b, 1_000);

        // One thread moves a -> b, the other b -> a, each locking (from, to) in its own order.
        // Without a global lock order PostgreSQL detects a deadlock and kills one transaction.
        List<Callable<Integer>> tasks = List.of(
                () -> transfers(a, b, 50),
                () -> transfers(b, a, 50));

        assertThat(Concurrently.run(tasks)).containsExactly(50, 50);
        assertThat(ledger.balance(a).amount() + ledger.balance(b).amount()).isEqualTo(2_000);
    }

    @Test
    void lockingNeedsATransaction() {
        long a = newCustomerAccount(jdbc, "CUSTOMER_AVAILABLE", "USD");
        assertThatThrownBy(() -> ledger.lockAccounts(a)).isInstanceOf(Exception.class);
    }

    @Test
    void platformAccountsAreNeverLocked() {
        long bankCash = platformAccount(jdbc, "BANK_CASH", "ASSET", "USD");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> ledger.lockAccounts(bankCash)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private int transfers(long from, long to, int count) {
        for (int i = 0; i < count; i++) {
            tx.executeWithoutResult(s -> {
                ledger.lockAccounts(from, to);
                ledger.post(new JournalEntry("TEST_TRANSFER", uniqueReference(), List.of(
                        Posting.debit(from, 1, "USD"),
                        Posting.credit(to, 1, "USD"))));
            });
        }
        return count;
    }

    private void seed(long account, long amount) {
        ledger.post(new JournalEntry("TEST_SEED", uniqueReference(), List.of(
                Posting.debit(platformAccount(jdbc, "BANK_CASH", "ASSET", "USD"), amount, "USD"),
                Posting.credit(account, amount, "USD"))));
    }
}
