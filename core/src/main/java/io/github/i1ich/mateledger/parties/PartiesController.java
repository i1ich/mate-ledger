package io.github.i1ich.mateledger.parties;

import io.github.i1ich.mateledger.ledger.Accounts;
import io.github.i1ich.mateledger.ledger.CustomerAccounts;
import io.github.i1ich.mateledger.web.CurrentMerchant;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PartiesController {

    static final String CURRENCY = "USD";

    record CreatePartyRequest(@NotBlank @Size(max = 200) String name) {
    }

    record MerchantCreated(UUID id, String name, String apiKey, long payableAccountId, OffsetDateTime createdAt) {
    }

    record CustomerResponse(UUID id, UUID merchantId, String name, String status, CustomerAccounts accounts,
                            OffsetDateTime createdAt) {
    }

    private final MerchantDirectory merchants;
    private final CustomerDirectory customers;
    private final Accounts accounts;

    PartiesController(MerchantDirectory merchants, CustomerDirectory customers, Accounts accounts) {
        this.merchants = merchants;
        this.customers = customers;
        this.accounts = accounts;
    }

    @PostMapping("/v1/merchants")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public MerchantCreated createMerchant(@Valid @RequestBody CreatePartyRequest request) {
        UUID id = UUID.randomUUID();
        String apiKey = ApiKeys.generate();
        OffsetDateTime createdAt = merchants.insert(id, request.name(), ApiKeys.hash(apiKey));
        long payable = accounts.createMerchantPayable(id, CURRENCY);
        return new MerchantCreated(id, request.name(), apiKey, payable, createdAt);
    }

    @PostMapping("/v1/customers")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public CustomerResponse createCustomer(@RequestAttribute(CurrentMerchant.ATTRIBUTE) UUID merchantId,
                                           @Valid @RequestBody CreatePartyRequest request) {
        UUID id = UUID.randomUUID();
        OffsetDateTime createdAt = customers.insert(id, merchantId, request.name());
        CustomerAccounts wallet = accounts.createCustomerAccounts(id, CURRENCY);
        return new CustomerResponse(id, merchantId, request.name(), CustomerDirectory.Status.ACTIVE.name(), wallet, createdAt);
    }
}
