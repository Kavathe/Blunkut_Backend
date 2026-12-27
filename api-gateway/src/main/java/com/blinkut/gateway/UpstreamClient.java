package com.blinkut.gateway;

import com.blinkut.gateway.GatewaySettings.Route;
import jakarta.annotation.PreDestroy;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public class UpstreamClient {
    private static final List<String> RESPONSE_HEADERS = List.of(HttpHeaders.CONTENT_TYPE, HttpHeaders.CACHE_CONTROL,
            HttpHeaders.WWW_AUTHENTICATE, HttpHeaders.RETRY_AFTER);
    private final GatewaySettings settings;
    private final Map<Route, HttpClient> clients = new EnumMap<>(Route.class);

    public UpstreamClient(GatewaySettings settings) {
        this.settings = settings;
        // Separate pools so slow connections on the reservation path cannot exhaust the read path.
        for (Route route : Route.values()) {
            clients.put(route, HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER).build());
        }
    }

    @PreDestroy
    void close() {
        clients.values().forEach(HttpClient::shutdownNow);
    }

    ResponseEntity<?> forward(Route route, String path, byte[] body, String token, String key, String signature) {
        var policy = settings.routes().get(route);
        var builder = HttpRequest.newBuilder(policy.upstream().resolve(path))
                .header(RequestTelemetry.HEADER, RequestTelemetry.currentId())
                .timeout(Duration.ofMillis(policy.timeoutMs())).header("Accept", "application/json");
        // Only these headers cross the boundary. Never forward Host, cookies, X-Checkout-Key or buyer headers.
        if (token != null) builder.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        if (key != null) builder.header("Idempotency-Key", key);
        if (signature != null) builder.header("X-Signature", signature);
        if (body != null) {
            builder.header(HttpHeaders.CONTENT_TYPE, "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
        }
        var pending = clients.get(route).sendAsync(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        try {
            // Also bound time spent waiting for a slow body after response headers arrive.
            var response = pending.get(policy.timeoutMs(), TimeUnit.MILLISECONDS);
            HttpHeaders headers = new HttpHeaders();
            for (String name : RESPONSE_HEADERS) {
                response.headers().firstValue(name).ifPresent(value -> headers.set(name, value));
            }
            if (response.statusCode() == 429 && !headers.containsHeader(HttpHeaders.RETRY_AFTER)) {
                headers.set(HttpHeaders.RETRY_AFTER, "1");
            }
            return ResponseEntity.status(response.statusCode()).headers(headers).body(response.body());
        } catch (InterruptedException stopped) {
            pending.cancel(true);
            org.slf4j.MDC.put("reason", "GATEWAY_STOPPING");
            Thread.currentThread().interrupt();
            return ResponseEntity.status(503).body(Map.of("code", "GATEWAY_STOPPING"));
        } catch (TimeoutException timeout) {
            org.slf4j.MDC.put("reason", "UPSTREAM_TIMEOUT");
            pending.cancel(true);
            return ResponseEntity.status(504).body(Map.of("code", "UPSTREAM_TIMEOUT"));
        } catch (ExecutionException failure) {
            boolean timedOut = failure.getCause() instanceof HttpTimeoutException;
            org.slf4j.MDC.put("reason", timedOut ? "UPSTREAM_TIMEOUT" : "UPSTREAM_UNAVAILABLE");
            return timedOut
                    ? ResponseEntity.status(504).body(Map.of("code", "UPSTREAM_TIMEOUT"))
                    : ResponseEntity.status(502).body(Map.of("code", "UPSTREAM_UNAVAILABLE"));
        }
    }
}
