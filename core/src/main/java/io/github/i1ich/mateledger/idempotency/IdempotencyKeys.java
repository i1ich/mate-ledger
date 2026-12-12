package io.github.i1ich.mateledger.idempotency;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Optional;

/** Reads and validates the {@code Idempotency-Key} header. */
final class IdempotencyKeys {

    static final String HEADER = "Idempotency-Key";
    static final int MAX_LENGTH = 255;

    private IdempotencyKeys() {
    }

    static Optional<String> read(HttpServletRequest request) {
        String key = request.getHeader(HEADER);
        if (key == null || key.isBlank() || key.length() > MAX_LENGTH) {
            return Optional.empty();
        }
        return Optional.of(key);
    }
}
