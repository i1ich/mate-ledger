package io.github.i1ich.mateledger.payments;

import io.github.i1ich.mateledger.web.CurrentMerchant;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/payments")
class PaymentController {

    record CreatePaymentRequest(
            @NotNull UUID customerId,
            @NotNull @Positive Long amount,
            @NotBlank String currency,
            @Size(max = 500) String description) {
    }

    record AmountRequest(@Positive Long amount) {
    }

    record PaymentResponse(UUID id, UUID merchantId, UUID customerId, long amount, String currency,
                           String description, PaymentStatus status, String declineCode, long capturedAmount,
                           long refundedAmount, long feeAmount, OffsetDateTime createdAt, OffsetDateTime updatedAt) {

        static PaymentResponse of(Payment p) {
            return new PaymentResponse(p.id(), p.merchantId(), p.customerId(), p.amount(), p.currency(),
                    p.description(), p.status(), p.declineCode(), p.capturedAmount(), p.refundedAmount(),
                    p.feeAmount(), p.createdAt(), p.updatedAt());
        }
    }

    private final PaymentService service;

    PaymentController(PaymentService service) {
        this.service = service;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    PaymentResponse create(@RequestAttribute(CurrentMerchant.ATTRIBUTE) UUID merchantId,
                           @Valid @RequestBody CreatePaymentRequest r) {
        return PaymentResponse.of(service.create(merchantId, r.customerId(), r.amount(), r.currency(), r.description()));
    }

    @GetMapping("/{paymentId}")
    PaymentResponse get(@RequestAttribute(CurrentMerchant.ATTRIBUTE) UUID merchantId, @PathVariable UUID paymentId) {
        return PaymentResponse.of(service.get(merchantId, paymentId));
    }

    @PostMapping("/{paymentId}/authorize")
    PaymentResponse authorize(@RequestAttribute(CurrentMerchant.ATTRIBUTE) UUID merchantId,
                              @PathVariable UUID paymentId) {
        return PaymentResponse.of(service.authorize(merchantId, paymentId));
    }

    @PostMapping("/{paymentId}/capture")
    PaymentResponse capture(@RequestAttribute(CurrentMerchant.ATTRIBUTE) UUID merchantId,
                            @PathVariable UUID paymentId,
                            @Valid @RequestBody(required = false) AmountRequest r) {
        return PaymentResponse.of(service.capture(merchantId, paymentId, r == null ? null : r.amount()));
    }

    @PostMapping("/{paymentId}/void")
    PaymentResponse voidPayment(@RequestAttribute(CurrentMerchant.ATTRIBUTE) UUID merchantId,
                                @PathVariable UUID paymentId) {
        return PaymentResponse.of(service.voidPayment(merchantId, paymentId));
    }

    @PostMapping("/{paymentId}/refund")
    PaymentResponse refund(@RequestAttribute(CurrentMerchant.ATTRIBUTE) UUID merchantId,
                           @PathVariable UUID paymentId,
                           @Valid @RequestBody(required = false) AmountRequest r) {
        return PaymentResponse.of(service.refund(merchantId, paymentId, r == null ? null : r.amount()));
    }
}
