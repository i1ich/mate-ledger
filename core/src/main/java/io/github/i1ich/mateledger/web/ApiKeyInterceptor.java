package io.github.i1ich.mateledger.web;

import io.github.i1ich.mateledger.parties.MerchantDirectory;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.servlet.HandlerInterceptor;

/** Resolves {@code Authorization: Bearer <api key>} to a merchant id, or answers 401. */
class ApiKeyInterceptor implements HandlerInterceptor {

    private static final String PREFIX = "Bearer ";

    private final MerchantDirectory merchants;

    ApiKeyInterceptor(MerchantDirectory merchants) {
        this.merchants = merchants;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(PREFIX)) {
            throw ApiException.unauthorized();
        }
        var merchantId = merchants.findByApiKey(header.substring(PREFIX.length()).trim())
                .orElseThrow(ApiException::unauthorized);
        request.setAttribute(CurrentMerchant.ATTRIBUTE, merchantId);
        return true;
    }
}
