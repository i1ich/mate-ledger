package io.github.i1ich.mateledger.web;

import io.github.i1ich.mateledger.idempotency.IdempotencyKeyInterceptor;
import io.github.i1ich.mateledger.parties.MerchantDirectory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
class WebConfig implements WebMvcConfigurer {

    private final MerchantDirectory merchants;

    private final String internalKey;

    WebConfig(MerchantDirectory merchants, @Value("${mate.internal.api-key:}") String internalKey) {
        this.merchants = merchants;
        this.internalKey = internalKey;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new InternalKeyInterceptor(internalKey)).addPathPatterns("/internal/**");
        registry.addInterceptor(new ApiKeyInterceptor(merchants))
                .addPathPatterns("/v1/**")
                // Merchant sign-up is how a merchant gets its first key.
                .excludePathPatterns("/v1/merchants");
        // After authentication, so a missing API key is a 401 and not a 400. Sign-up needs a key too.
        registry.addInterceptor(new IdempotencyKeyInterceptor()).addPathPatterns("/v1/**");
    }
}
