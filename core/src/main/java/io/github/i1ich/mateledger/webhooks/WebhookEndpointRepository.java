package io.github.i1ich.mateledger.webhooks;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class WebhookEndpointRepository {

    private static final String RETURNING = "RETURNING id, url, secret, created_at, previous_secret_expires_at";

    private final JdbcClient jdbc;

    WebhookEndpointRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    WebhookEndpoint insert(UUID merchantId, String url, String secret) {
        return jdbc.sql("INSERT INTO core.webhook_endpoint (merchant_id, url, secret) VALUES (?, ?, ?) " + RETURNING)
                .params(merchantId, url, secret)
                .query(WebhookEndpointRepository::map)
                .single();
    }

    /**
     * The secret in use becomes the previous one for 24 hours. One statement, so two rotations at
     * once run one after the other. Rotating again within the day drops the oldest secret.
     */
    Optional<WebhookEndpoint> rotate(UUID id, UUID merchantId, String secret) {
        return jdbc.sql("""
                UPDATE core.webhook_endpoint
                SET previous_secret = secret, secret = ?,
                    previous_secret_expires_at = now() + interval '24 hours'
                WHERE id = ? AND merchant_id = ?
                """ + RETURNING)
                .params(secret, id, merchantId)
                .query(WebhookEndpointRepository::map)
                .optional();
    }

    private static WebhookEndpoint map(ResultSet rs, int row) throws SQLException {
        return new WebhookEndpoint(rs.getObject("id", UUID.class), rs.getString("url"), rs.getString("secret"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("previous_secret_expires_at", OffsetDateTime.class));
    }
}
