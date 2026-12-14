package io.github.i1ich.mateledger.webhooks;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.i1ich.mateledger.IntegrationTest;
import io.github.i1ich.mateledger.support.ApiClient;
import io.github.i1ich.mateledger.support.ApiClient.Response;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.web.server.LocalServerPort;

class WebhookEndpointTest extends IntegrationTest {

    private static final String URL = "https://shop.test/webhooks";

    @LocalServerPort
    private int port;

    private ApiClient api;
    private String apiKey;

    @BeforeEach
    void merchant() {
        api = new ApiClient(port);
        apiKey = newMerchant();
    }

    private String newMerchant() {
        return api.post("/v1/merchants", null, Map.of("name", "Shop")).str("api_key");
    }

    private Response register(String url) {
        return api.post("/v1/webhook-endpoints", apiKey, Map.of("url", url));
    }

    private record Secrets(String current, String previous, OffsetDateTime previousExpiresAt) {
    }

    private Secrets stored(String endpointId) {
        return jdbc.sql("""
                SELECT secret, previous_secret, previous_secret_expires_at
                FROM core.webhook_endpoint WHERE id = ?
                """).param(UUID.fromString(endpointId))
                .query((rs, i) -> new Secrets(rs.getString(1), rs.getString(2), rs.getObject(3, OffsetDateTime.class)))
                .single();
    }

    @Test
    void registeringReturnsTheSigningSecret() {
        Response r = register(URL);

        assertThat(r.status()).as(r.body().toString()).isEqualTo(201);
        assertThat(r.str("url")).isEqualTo(URL);
        assertThat(r.str("secret")).startsWith("whsec_").hasSizeGreaterThan(40);
        assertThat(stored(r.str("id"))).isEqualTo(new Secrets(r.str("secret"), null, null));
    }

    @Test
    void rotationKeepsThePreviousSecretForADay() {
        Response created = register(URL);
        String id = created.str("id");

        Response rotated = api.post("/v1/webhook-endpoints/" + id + "/rotate-secret", apiKey, null);

        assertThat(rotated.status()).as(rotated.body().toString()).isEqualTo(200);
        assertThat(rotated.str("secret")).startsWith("whsec_").isNotEqualTo(created.str("secret"));
        Secrets secrets = stored(id);
        assertThat(secrets.current()).isEqualTo(rotated.str("secret"));
        assertThat(secrets.previous()).isEqualTo(created.str("secret"));
        assertThat(Duration.between(OffsetDateTime.now(), secrets.previousExpiresAt()))
                .isBetween(Duration.ofHours(23), Duration.ofHours(25));
        assertThat(OffsetDateTime.parse(rotated.str("previous_secret_expires_at")).toInstant())
                .isEqualTo(secrets.previousExpiresAt().toInstant());
    }

    @Test
    void aRetriedRegistrationCreatesOneEndpoint() {
        String key = UUID.randomUUID().toString();
        var body = Map.of("url", URL);

        Response first = api.post("/v1/webhook-endpoints", apiKey, key, body);
        Response second = api.post("/v1/webhook-endpoints", apiKey, key, body);

        assertThat(second.body()).isEqualTo(first.body());
        assertThat(jdbc.sql("""
                SELECT count(*) FROM core.webhook_endpoint
                WHERE merchant_id = (SELECT merchant_id FROM core.webhook_endpoint WHERE id = ?)
                """).param(UUID.fromString(first.str("id"))).query(Long.class).single()).isOne();
    }

    @Test
    void anotherMerchantCannotRotateTheSecret() {
        String id = register(URL).str("id");
        Secrets before = stored(id);

        Response r = api.post("/v1/webhook-endpoints/" + id + "/rotate-secret", newMerchant(), null);

        assertThat(r.status()).isEqualTo(404);
        assertThat(stored(id)).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "shop.test/webhooks", "ftp://shop.test/", "https://", "https://user:pw@shop.test/",
            "https://shop.test/#part", "http://shop test/"})
    void onlyPlainHttpUrlsAreAccepted(String url) {
        Response r = register(url);

        assertThat(r.status()).as(r.body().toString()).isEqualTo(400);
        assertThat(r.code()).isEqualTo("validation_error");
    }
}
