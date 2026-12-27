package com.blinkut.catalog.security;

import com.blinkut.catalog.RequestTelemetry;
import jakarta.servlet.DispatcherType;
import java.time.Duration;
import java.util.Base64;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfig {
    @Value("${METRICS_SCRAPE_KEY:}")
    private String metricsKey;

    @Bean
    JwtDecoder catalogDecoder(@Value("${catalog.jwt.secret-base64}") String encoded,
                              @Value("${catalog.jwt.issuer}") String issuer) {
        byte[] key = Base64.getDecoder().decode(encoded);
        if (key.length < 32) throw new IllegalStateException("Set CATALOG_JWT_SECRET_BASE64 to at least 32 random bytes in Base64");
        var decoder = NimbusJwtDecoder.withSecretKey(new SecretKeySpec(key, "HmacSHA256"))
                .macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<Jwt>(
                new JwtTimestampValidator(Duration.ZERO), new JwtIssuerValidator(issuer),
                jwt -> jwt.getSubject() != null && !jwt.getSubject().isBlank() && jwt.getExpiresAt() != null
                        && jwt.getAudience() != null && jwt.getAudience().contains("blinkut-catalog")
                        ? OAuth2TokenValidatorResult.success()
                        : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"))));
        return decoder;
    }

    @Bean
    SecurityFilterChain routes(HttpSecurity http, JwtDecoder decoder) throws Exception {
        return http.sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health",
                                "/actuator/health/liveness", "/actuator/health/readiness").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus")
                            .access(RequestTelemetry.scrape(metricsKey))
                        .requestMatchers(HttpMethod.GET, "/api/stores/*/products").hasAuthority("SCOPE_catalog:read")
                        .requestMatchers(HttpMethod.GET, "/api/stores/*/restock-suggestions")
                            .hasAuthority("SCOPE_restock:read")
                        .anyRequest().denyAll())
                .oauth2ResourceServer(server -> server.jwt(jwt -> jwt.decoder(decoder))).build();
    }
}
