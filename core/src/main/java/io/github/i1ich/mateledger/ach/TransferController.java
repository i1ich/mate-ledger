package io.github.i1ich.mateledger.ach;

import io.github.i1ich.mateledger.web.CurrentMerchant;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class TransferController {

    private static final String ACCOUNT_NUMBER = "[0-9]{4,17}";

    record CreateDepositRequest(
            @NotNull UUID customerId,
            @NotNull @Positive Long amount,
            @NotBlank String currency,
            @NotNull @Pattern(regexp = ACCOUNT_NUMBER) String accountNumber) {
    }

    record CreatePayoutRequest(
            @NotNull @Positive Long amount,
            @NotBlank String currency,
            @NotNull @Pattern(regexp = ACCOUNT_NUMBER) String accountNumber) {
    }

    private final TransferService service;

    TransferController(TransferService service) {
        this.service = service;
    }

    @PostMapping("/v1/deposits")
    @ResponseStatus(HttpStatus.CREATED)
    DepositResponse deposit(@RequestAttribute(CurrentMerchant.ATTRIBUTE) UUID merchantId,
                            @Valid @RequestBody CreateDepositRequest r) {
        return DepositResponse.of(service.deposit(merchantId, r.customerId(), r.amount(), r.currency(),
                r.accountNumber()));
    }

    @PostMapping("/v1/payouts")
    @ResponseStatus(HttpStatus.CREATED)
    PayoutResponse payout(@RequestAttribute(CurrentMerchant.ATTRIBUTE) UUID merchantId,
                          @Valid @RequestBody CreatePayoutRequest r) {
        return PayoutResponse.of(service.payout(merchantId, r.amount(), r.currency(), r.accountNumber()));
    }
}
