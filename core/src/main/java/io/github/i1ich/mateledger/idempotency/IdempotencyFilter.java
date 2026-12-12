package io.github.i1ich.mateledger.idempotency;

import io.github.i1ich.mateledger.parties.MerchantDirectory;
import io.github.i1ich.mateledger.web.ApiException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.util.ContentCachingResponseWrapper;

/**
 * Idempotency for every {@code POST /v1/**} write, implemented once for all endpoints.
 *
 * <p>The request runs inside one transaction that this filter opens (the services' own
 * {@code @Transactional} methods join it):
 * <ol>
 *   <li>claim the key: {@code INSERT ... ON CONFLICT DO NOTHING};</li>
 *   <li>claimed: run the controller, store the 2xx response in the key row, commit;</li>
 *   <li>not claimed (the insert waited for a concurrent request and lost): compare the request
 *       hash, then replay the stored response, or answer 422 {@code idempotency_key_reused}.</li>
 * </ol>
 * Anything but a 2xx rolls the transaction back, key row included, so the client may retry with
 * the same key. A decline for insufficient funds is a 200 and is therefore stored like any result.
 *
 * <p>The response body is held back until the commit succeeded, so a client never sees a success
 * that was not committed.
 *
 * <p>{@code POST /v1/merchants} is skipped: there is no merchant to scope the key to, and replaying
 * would mean storing the plaintext API key. The header is still required (see
 * {@link IdempotencyKeyInterceptor}); see docs/design.md.
 */
@Component
class IdempotencyFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyFilter.class);
    private static final String BEARER = "Bearer ";
    private static final int MAX_BODY_BYTES = 1 << 20;

    /** Result of the transactional part, handled after the transaction is over. */
    private sealed interface Outcome {
        /** Controller ran and its 2xx response was stored; the wrapper holds the bytes to send. */
        record Processed() implements Outcome {
        }

        record Replay(int status, String body) implements Outcome {
        }

        record Reused() implements Outcome {
        }
    }

    /** Thrown inside the transaction to roll it back when the controller did not succeed. */
    private static final class NotSuccessful extends RuntimeException {
        NotSuccessful() {
            super(null, null, false, false);
        }
    }

    private final MerchantDirectory merchants;
    private final IdempotencyRepository repository;
    private final TransactionTemplate transaction;
    private final HandlerExceptionResolver exceptions;

    IdempotencyFilter(MerchantDirectory merchants, IdempotencyRepository repository,
                      PlatformTransactionManager transactionManager,
                      @Qualifier("handlerExceptionResolver") HandlerExceptionResolver exceptions) {
        this.merchants = merchants;
        this.repository = repository;
        this.transaction = new TransactionTemplate(transactionManager);
        this.exceptions = exceptions;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return !"POST".equals(request.getMethod()) || !path.startsWith("/v1/") || path.equals("/v1/merchants");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        UUID merchantId = authenticatedMerchant(request);
        String key = IdempotencyKeys.read(request).orElse(null);
        if (merchantId == null || key == null) {
            // Let the interceptors answer 401 / 400 in the normal way.
            chain.doFilter(request, response);
            return;
        }

        byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            response.sendError(413);
            return;
        }
        CachedBodyRequest cachedRequest = new CachedBodyRequest(request, body);
        ContentCachingResponseWrapper cachedResponse = new ContentCachingResponseWrapper(response);
        byte[] hash = RequestFingerprint.of(request.getMethod(), request.getRequestURI(), body);

        Outcome outcome;
        try {
            outcome = transaction.execute(tx -> {
                if (!repository.tryClaim(merchantId, key, hash)) {
                    return replayOrReject(merchantId, key, hash);
                }
                try {
                    chain.doFilter(cachedRequest, cachedResponse);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                } catch (ServletException e) {
                    throw new IllegalStateException(e);
                }
                int status = cachedResponse.getStatus();
                if (status < 200 || status > 299) {
                    throw new NotSuccessful();
                }
                repository.complete(merchantId, key, status, bodyOf(cachedResponse));
                return new Outcome.Processed();
            });
        } catch (NotSuccessful e) {
            // 4xx or 5xx: everything was rolled back. Send what the controller answered.
            cachedResponse.copyBodyToResponse();
            return;
        } catch (RuntimeException e) {
            log.error("Idempotent request failed", e);
            cachedResponse.resetBuffer();
            exceptions.resolveException(request, response, null, e);
            return;
        }

        switch (outcome) {
            case Outcome.Processed p -> cachedResponse.copyBodyToResponse();
            case Outcome.Replay r -> writeReplay(response, r);
            case Outcome.Reused r -> exceptions.resolveException(request, response, null, ApiException.unprocessable(
                    "idempotency_key_reused", "this Idempotency-Key was already used with a different request"));
        }
    }

    private Outcome replayOrReject(UUID merchantId, String key, byte[] hash) {
        var stored = repository.find(merchantId, key).orElseThrow(
                () -> new IllegalStateException("idempotency key vanished after a conflict"));
        if (!MessageDigest.isEqual(stored.requestHash(), hash)) {
            return new Outcome.Reused();
        }
        if (stored.responseStatus() == null) {
            // Committed rows are always completed; seeing one without a response is a bug.
            throw new IllegalStateException("idempotency key has no stored response");
        }
        return new Outcome.Replay(stored.responseStatus(), stored.responseBody());
    }

    private UUID authenticatedMerchant(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER)) {
            return null;
        }
        return merchants.findByApiKey(header.substring(BEARER.length()).trim()).orElse(null);
    }

    private static String bodyOf(ContentCachingResponseWrapper response) {
        byte[] bytes = response.getContentAsByteArray();
        return bytes.length == 0 ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeReplay(HttpServletResponse response, Outcome.Replay replay) throws IOException {
        response.setStatus(replay.status());
        response.setHeader("Idempotent-Replayed", "true");
        if (replay.body() != null) {
            response.setContentType("application/json");
            response.setCharacterEncoding("UTF-8");
            response.getOutputStream().write(replay.body().getBytes(StandardCharsets.UTF_8));
        }
    }
}
