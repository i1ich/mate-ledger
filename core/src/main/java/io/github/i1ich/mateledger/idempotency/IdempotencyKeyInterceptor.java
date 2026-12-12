package io.github.i1ich.mateledger.idempotency;

import io.github.i1ich.mateledger.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Every {@code POST /v1/**} must carry a usable {@code Idempotency-Key}, else 400. Runs after the
 * API key check, so a caller without credentials gets 401, not 400.
 *
 * <p>This only rejects. The replay logic is in {@link IdempotencyFilter}, which has to wrap the
 * whole request in a transaction and so cannot be an interceptor.
 */
public class IdempotencyKeyInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if ("POST".equals(request.getMethod()) && IdempotencyKeys.read(request).isEmpty()) {
            throw ApiException.badRequest("missing_idempotency_key",
                    "the Idempotency-Key header is required (1-%d characters)".formatted(IdempotencyKeys.MAX_LENGTH));
        }
        return true;
    }
}
