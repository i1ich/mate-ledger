package io.github.i1ich.mateledger.webhooks;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A registered endpoint together with its current signing secret, which is returned only when it is
 * issued. {@code previousSecretExpiresAt} is present after a rotation only.
 */
record WebhookEndpoint(UUID id, String url, String secret, OffsetDateTime createdAt,
                       @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime previousSecretExpiresAt) {
}
