package io.github.i1ich.mateledger.webhooks;

import java.security.SecureRandom;
import java.util.Base64;

/**
 * Signing secrets: 256 random bits. Unlike an API key, the secret is stored as it is, because
 * signing a request needs the secret itself and not a hash of it.
 */
final class Secrets {

    private static final SecureRandom RANDOM = new SecureRandom();

    private Secrets() {
    }

    static String generate() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return "whsec_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
