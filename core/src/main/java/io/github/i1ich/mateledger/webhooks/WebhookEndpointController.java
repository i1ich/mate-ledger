package io.github.i1ich.mateledger.webhooks;

import io.github.i1ich.mateledger.web.ApiException;
import io.github.i1ich.mateledger.web.CurrentMerchant;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Where a merchant wants its events sent. Core only stores the endpoint; the Go dispatcher sends,
 * and it is the dispatcher that refuses private addresses, because only the address it actually
 * connects to matters.
 */
@RestController
@RequestMapping("/v1/webhook-endpoints")
class WebhookEndpointController {

    record CreateEndpointRequest(@NotBlank @Size(max = 2000) String url) {
    }

    private final WebhookEndpointRepository repository;

    WebhookEndpointController(WebhookEndpointRepository repository) {
        this.repository = repository;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    WebhookEndpoint create(@RequestAttribute(CurrentMerchant.ATTRIBUTE) UUID merchantId,
                           @Valid @RequestBody CreateEndpointRequest request) {
        requireHttpUrl(request.url());
        return repository.insert(merchantId, request.url(), Secrets.generate());
    }

    @PostMapping("/{endpointId}/rotate-secret")
    WebhookEndpoint rotateSecret(@RequestAttribute(CurrentMerchant.ATTRIBUTE) UUID merchantId,
                                 @PathVariable UUID endpointId) {
        return repository.rotate(endpointId, merchantId, Secrets.generate())
                .orElseThrow(() -> ApiException.notFound("webhook endpoint"));
    }

    private static void requireHttpUrl(String url) {
        try {
            URI uri = new URI(url);
            boolean http = "http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme());
            if (http && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawFragment() == null) {
                return;
            }
        } catch (URISyntaxException e) {
            // Falls through to the same answer as any other unusable URL.
        }
        throw ApiException.badRequest("validation_error",
                "url must be an absolute http or https URL without credentials or fragment");
    }
}
