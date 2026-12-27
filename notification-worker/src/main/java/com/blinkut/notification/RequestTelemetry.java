package com.blinkut.notification;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

/** Keep the same small filter in each independently buildable Spring application. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class RequestTelemetry extends OncePerRequestFilter {
    public static final String HEADER = "X-Correlation-ID";
    public static final String ID = "correlation_id";
    private static final Logger log = LoggerFactory.getLogger(RequestTelemetry.class);
    private static final Pattern SAFE_ID = Pattern.compile("[a-zA-Z0-9._-]{1,64}");

    public static String safeId(String value) {
        return value != null && SAFE_ID.matcher(value).matches() ? value : UUID.randomUUID().toString();
    }

    public static String currentId() {
        return safeId(MDC.get(ID));
    }

    // Only for GET /actuator/prometheus. Buyer credentials cannot authorize scraping.
    public static AuthorizationManager<RequestAuthorizationContext> scrape(String key) {
        byte[] expected = key.getBytes(StandardCharsets.UTF_8);
        return (auth, context) -> {
            var values = context.getRequest().getHeaders("X-Metrics-Key");
            String supplied = values.hasMoreElements() ? values.nextElement() : "";
            return new AuthorizationDecision(expected.length >= 32 && !key.isBlank() && !values.hasMoreElements()
                    && MessageDigest.isEqual(expected, supplied.getBytes(StandardCharsets.UTF_8)));
        };
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var previous = MDC.getCopyOfContextMap();
        var values = request.getHeaders(HEADER);
        String candidate = values.hasMoreElements() ? values.nextElement() : null;
        String id = safeId(values.hasMoreElements() ? null : candidate);
        response.setHeader(HEADER, id);
        MDC.put(ID, id);
        MDC.remove("reason");
        long start = System.nanoTime();
        boolean completed = false;
        try {
            chain.doFilter(request, response);
            completed = true;
        } finally {
            try {
                // Security can reject before MVC resolves the route. Never log arbitrary URLs or bodies.
                Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
                String route = pattern != null ? pattern.toString()
                        : "/api/checkout".equals(request.getRequestURI()) ? "/api/checkout" : "unmatched";
                if (!request.getRequestURI().startsWith("/actuator/")) {
                    int status = completed || response.getStatus() >= 400 ? response.getStatus() : 500;
                    log.atInfo().addKeyValue("event", "http_request").addKeyValue("route", route)
                            .addKeyValue("method", request.getMethod()).addKeyValue("status", status)
                            .addKeyValue("duration_ms", (System.nanoTime() - start) / 1_000_000.0)
                            .log("HTTP request");
                }
            } finally {
                if (previous == null) MDC.clear();
                else MDC.setContextMap(previous);
            }
        }
    }
}
