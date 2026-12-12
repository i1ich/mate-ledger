package io.github.i1ich.mateledger.web;

import io.github.i1ich.mateledger.idempotency.IdempotencyKeyInterceptor;
import io.github.i1ich.mateledger.parties.MerchantDirectory;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
class WebConfig implements WebMvcConfigurer {

    private final MerchantDirectory merchants;

    WebConfig(MerchantDirectory merchants) {
        this.merchants = merchants;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new ApiKeyInterceptor(merchants))
                .addPathPatterns("/v1/**")
                // Merchant sign-up is how a merchant gets its first key.
                .excludePathPatterns("/v1/merchants");
        // After authentication, so a missing API key is a 401 and not a 400. Sign-up needs a key too.
        registry.addInterceptor(new IdempotencyKeyInterceptor()).addPathPatterns("/v1/**");
    }
}
