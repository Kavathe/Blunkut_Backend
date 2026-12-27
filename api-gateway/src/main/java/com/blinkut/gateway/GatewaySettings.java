package com.blinkut.gateway;

import java.net.URI;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("gateway")
public record GatewaySettings(boolean evalEnabled, Set<String> flashProducts, int flashRate, int flashBurst,
                              int queueCapacity, int queueTtlSeconds, Map<Route, Policy> routes) {
    public enum Route { RESERVE, CHECKOUT, CATALOG, RESTOCK, ORDER, NOTIFICATIONS, WEBHOOK, SETUP }

    public record Policy(URI upstream, int rate, int burst, int maxInFlight, int timeoutMs) {
        public Policy {
            if (upstream == null || upstream.getHost() == null || upstream.getUserInfo() != null
                    || !Set.of("http", "https").contains(upstream.getScheme())
                    || !upstream.getPath().isEmpty() || upstream.getQuery() != null || upstream.getFragment() != null) {
                throw new IllegalArgumentException("Upstream must be an HTTP(S) origin without a trailing slash");
            }
            checkBucket(rate, burst);
            if (maxInFlight < 1 || timeoutMs < 1) throw new IllegalArgumentException("Invalid capacity or timeout");
        }
    }

    public GatewaySettings {
        checkBucket(flashRate, flashBurst);
        if (queueCapacity < 1 || queueCapacity > 100000 || queueTtlSeconds < 2 || queueTtlSeconds > 3600) {
            throw new IllegalArgumentException("Expected queue size 1..100000 and TTL 2..3600 seconds");
        }
        if (routes == null || routes.size() != Route.values().length) throw new IllegalArgumentException("Missing route");
        routes = Map.copyOf(routes);
        flashProducts = flashProducts == null ? Set.of() : Set.copyOf(flashProducts);
    }

    public boolean flash(String product) {
        return flashProducts.contains("*") || flashProducts.contains(product);
    }

    private static void checkBucket(int rate, int burst) {
        if (rate < 1 || rate > 1000000 || burst < 1 || burst > 1000000) {
            throw new IllegalArgumentException("Rate and burst must be between 1 and 1000000");
        }
    }
}
