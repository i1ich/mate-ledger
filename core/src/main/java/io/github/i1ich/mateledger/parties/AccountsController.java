package io.github.i1ich.mateledger.parties;

import io.github.i1ich.mateledger.ledger.Accounts;
import io.github.i1ich.mateledger.ledger.Balance;
import io.github.i1ich.mateledger.ledger.Ledger;
import io.github.i1ich.mateledger.web.ApiException;
import io.github.i1ich.mateledger.web.CurrentMerchant;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AccountsController {

    private final Accounts accounts;
    private final Ledger ledger;

    AccountsController(Accounts accounts, Ledger ledger) {
        this.accounts = accounts;
        this.ledger = ledger;
    }

    @GetMapping("/v1/accounts/{accountId}/balance")
    public Balance balance(@RequestAttribute(CurrentMerchant.ATTRIBUTE) UUID merchantId, @PathVariable long accountId) {
        if (!accounts.visibleToMerchant(accountId, merchantId)) {
            throw ApiException.notFound("account");
        }
        return ledger.balance(accountId);
    }
}
