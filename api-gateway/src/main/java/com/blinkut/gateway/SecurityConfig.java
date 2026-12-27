package com.blinkut.gateway;

import jakarta.servlet.DispatcherType;
import java.time.Duration;
import java.util.Base64;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

@Configuration(proxyBeanMethods = false)
public class SecurityConfig {
    @Value("${METRICS_SCRAPE_KEY:}")
    private String metricsKey;

    @Bean
    JwtDecoder decoder(@Value("${gateway.jwt-key}") String encoded, GatewaySettings settings) {
        byte[] key = Base64.getDecoder().decode(encoded);
        if (key.length < 32) throw new IllegalStateException("Set GATEWAY_JWT_SECRET_BASE64");
        var decoder = NimbusJwtDecoder.withSecretKey(new SecretKeySpec(key, "HmacSHA256"))
                .macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<Jwt>(
                new JwtTimestampValidator(Duration.ZERO),
                new JwtIssuerValidator(settings.evalEnabled() ? "blinkut-eval" : "blinkut"),
                jwt -> {
                    String id = jwt.getSubject();
                    if (id == null || id.isBlank() || id.length() > 128 || id.indexOf(0) >= 0
                            || jwt.getExpiresAt() == null || jwt.getAudience() == null) {
                        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
                    }
                    return OAuth2TokenValidatorResult.success();
                }));
        return decoder;
    }

    private static AuthorizationManager<RequestAuthorizationContext> buyer(String audience, String scope) {
        return (authentication, context) -> new AuthorizationDecision(
                authentication.get() instanceof JwtAuthenticationToken token
                && token.getToken().getAudience().contains(audience)
                && token.getAuthorities().stream().anyMatch(a -> ("SCOPE_" + scope).equals(a.getAuthority())));
    }

    @Bean
    SecurityFilterChain routes(HttpSecurity http, JwtDecoder decoder) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health",
                                "/actuator/health/liveness", "/actuator/health/readiness").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus")
                            .access(RequestTelemetry.scrape(metricsKey))
                        // Setup is disabled separately. Checkout authenticates signed webhook bytes.
                        .requestMatchers(HttpMethod.POST, "/api/eval/setup", "/api/payments/webhook").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/cart/reserve", GatewayController.NEAREST)
                            .access(buyer("blinkut-inventory", "inventory:reserve"))
                        .requestMatchers(HttpMethod.POST, "/api/checkout")
                            .access(buyer("blinkut-checkout", "checkout:order"))
                        .requestMatchers(HttpMethod.GET, "/api/orders/*")
                            .access(buyer("blinkut-checkout", "checkout:order"))
                        .requestMatchers(HttpMethod.GET, "/api/stores/*/products")
                            .access(buyer("blinkut-catalog", "catalog:read"))
                        .requestMatchers(HttpMethod.GET, "/api/stores/*/restock-suggestions")
                            .access(buyer("blinkut-catalog", "restock:read"))
                        .requestMatchers(HttpMethod.GET, "/api/notifications")
                            .access(buyer("blinkut-notifications", "notifications:read"))
                        .anyRequest().denyAll())
                .oauth2ResourceServer(server -> server.jwt(jwt -> jwt.decoder(decoder)))
                .build();
    }
}
