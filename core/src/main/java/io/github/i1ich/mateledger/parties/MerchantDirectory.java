package io.github.i1ich.mateledger.parties;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class MerchantDirectory {

    private final JdbcClient jdbc;

    public MerchantDirectory(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Looks the key up by its hash. No constant-time compare is needed: the database compares
     * hashes, and the attacker never learns how close a guess was.
     */
    public Optional<UUID> findByApiKey(String apiKey) {
        return jdbc.sql("SELECT id FROM core.merchant WHERE api_key_hash = ?")
                .param(ApiKeys.hash(apiKey))
                .query(UUID.class)
                .optional();
    }

    OffsetDateTime insert(UUID id, String name, byte[] apiKeyHash) {
        return jdbc.sql("INSERT INTO core.merchant (id, name, api_key_hash) VALUES (?, ?, ?) RETURNING created_at")
                .params(id, name, apiKeyHash)
                .query(OffsetDateTime.class)
                .single();
    }
}
