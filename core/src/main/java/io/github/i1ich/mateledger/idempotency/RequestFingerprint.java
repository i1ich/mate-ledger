package io.github.i1ich.mateledger.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * SHA-256 of {@code method + path + canonical body}. The body is re-serialized with sorted keys and
 * no whitespace, so a client that reorders fields or pretty-prints on a retry is still recognized
 * as sending the same request.
 */
final class RequestFingerprint {

    private static final JsonMapper CANONICAL = JsonMapper.builder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();

    private RequestFingerprint() {
    }

    static byte[] of(String method, String path, byte[] body) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(method.getBytes(StandardCharsets.UTF_8));
            sha.update((byte) '\n');
            sha.update(path.getBytes(StandardCharsets.UTF_8));
            sha.update((byte) '\n');
            sha.update(canonical(body).getBytes(StandardCharsets.UTF_8));
            return sha.digest();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is always available", e);
        }
    }

    static String canonical(byte[] body) {
        if (body.length == 0) {
            return "";
        }
        try {
            return CANONICAL.writeValueAsString(CANONICAL.readValue(body, Object.class));
        } catch (JacksonException e) {
            // Not JSON: the controller will answer 400 and nothing is stored, so raw bytes are fine.
            return new String(body, StandardCharsets.UTF_8);
        }
    }
}
