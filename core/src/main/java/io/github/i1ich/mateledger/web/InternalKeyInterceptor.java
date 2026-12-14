package io.github.i1ich.mateledger.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * {@code /internal} takes one platform key, separate from merchant API keys, as
 * {@code Authorization: Bearer <key>}. With no key configured every request is refused.
 */
class InternalKeyInterceptor implements HandlerInterceptor {

    private final byte[] expected;

    InternalKeyInterceptor(String key) {
        this.expected = key.isBlank() ? null : ("Bearer " + key).getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String header = request.getHeader("Authorization");
        if (expected == null || header == null
                || !MessageDigest.isEqual(expected, header.getBytes(StandardCharsets.UTF_8))) {
            throw ApiException.unauthorized();
        }
        return true;
    }
}
