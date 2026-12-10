package io.github.i1ich.mateledger.ledger;

public class AccountNotFoundException extends RuntimeException {

    public AccountNotFoundException(long accountId) {
        super("account " + accountId + " does not exist");
    }
}
