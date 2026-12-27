package com.blinkut.inventory.security;

import com.blinkut.inventory.RequestTelemetry;
import com.blinkut.inventory.api.ApiError;
import jakarta.servlet.DispatcherType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import org.springframework.security.authorization.AuthorizationDecision;
import java.util.Base64;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import tools.jackson.databind.ObjectMapper;

@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfig {
    @Value("${METRICS_SCRAPE_KEY:}")
    private String metricsKey;

    public static final String EVAL_ISSUER = "blinkut-eval";
    public static final String AUDIENCE = "blinkut-inventory";
    public static final String RESERVE_SCOPE = "inventory:reserve";

    @Bean
    SecretKey inventoryJwtKey(@Value("${inventory.jwt.secret-base64:}") String encoded) {
        byte[] secret = Base64.getDecoder().decode(encoded);
        if (secret.length < 32) {
            throw new IllegalStateException("Set INVENTORY_JWT_SECRET_BASE64 to at least 32 random bytes in Base64");
        }
        return new SecretKeySpec(secret, "HmacSHA256");
    }

    @Bean
    @ConditionalOnProperty(name = "inventory.eval.enabled", havingValue = "true")
    JwtEncoder evaluationEncoder(SecretKey inventoryJwtKey) {
        return NimbusJwtEncoder.withSecretKey(inventoryJwtKey).algorithm(MacAlgorithm.HS256).build();
    }

    @Bean
    JwtDecoder inventoryDecoder(SecretKey inventoryJwtKey, @Value("${inventory.eval.enabled:false}") String eval) {
        var decoder = NimbusJwtDecoder.withSecretKey(inventoryJwtKey).macAlgorithm(MacAlgorithm.HS256).build();
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<Jwt>(
                new JwtTimestampValidator(Duration.ZERO),
                new JwtIssuerValidator("true".equalsIgnoreCase(eval) ? EVAL_ISSUER : "blinkut"),
                jwt -> {
                    String subject = jwt.getSubject();
                    if (subject == null || subject.isBlank() || subject.length() > 128 || subject.indexOf(0) >= 0
                            || jwt.getExpiresAt() == null || jwt.getAudience() == null
                            || !jwt.getAudience().contains(AUDIENCE)) {
                        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
                    }
                    return OAuth2TokenValidatorResult.success();
                }));
        return decoder;
    }

    @Bean
    SecurityFilterChain inventorySecurity(HttpSecurity http, JwtDecoder decoder, ObjectMapper json,
            @Value("${inventory.checkout-key:}") String checkoutKey) throws Exception {
        // Authentication failures happen before MVC and its controller advice.
        AuthenticationEntryPoint unauthorized = (request, response, failure) -> {
            response.setStatus(401);
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            json.writeValue(response.getOutputStream(),
                    new ApiError("UNAUTHENTICATED", "A valid bearer token is required."));
        };
        AccessDeniedHandler forbidden = (request, response, failure) -> {
            response.setStatus(403);
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            json.writeValue(response.getOutputStream(),
                    new ApiError("FORBIDDEN", "Insufficient permissions."));
        };

        // Disabled unless a separate service credential has been provisioned.
        byte[] expectedKey = checkoutKey.getBytes(StandardCharsets.UTF_8);
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health",
                                "/actuator/health/liveness", "/actuator/health/readiness").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/prometheus")
                            .access(RequestTelemetry.scrape(metricsKey))
                        .requestMatchers(HttpMethod.POST, "/internal/reservations/*/*")
                        .access((authentication, context) -> {
                            var keys = context.getRequest().getHeaders("X-Checkout-Key");
                            return new AuthorizationDecision(expectedKey.length >= 32 && !checkoutKey.isBlank()
                                    && keys.hasMoreElements()
                                    && MessageDigest.isEqual(expectedKey, keys.nextElement().getBytes(StandardCharsets.UTF_8))
                                    && !keys.hasMoreElements());
                        })
                        // The controller itself is absent when evaluation is disabled.
                        .requestMatchers(HttpMethod.POST, "/api/eval/setup").permitAll()
                        .requestMatchers("/api/cart/reserve", "/api/cart/reserve/nearest").hasAuthority("SCOPE_" + RESERVE_SCOPE)
                        .anyRequest().denyAll())
                .exceptionHandling(errors -> errors.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
                .oauth2ResourceServer(server -> server.jwt(jwt -> jwt.decoder(decoder))
                        .authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
                .build();
    }
}
