package com.blinkut.catalog.read;

import com.blinkut.catalog.CatalogApplication.Settings;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public class CatalogCache {
    private static final Logger log = LoggerFactory.getLogger(CatalogCache.class);
    // Only one key per store. The first miss creates a short-lived token. A concurrent
    // invalidation removes it, so a slow database read cannot repopulate stale data.
    private static final DefaultRedisScript<String> LOOKUP = new DefaultRedisScript<>("""
            local data = redis.call('HGET', KEYS[1], 'data')
            if data then return 'H' .. data end
            local token = redis.call('HGET', KEYS[1], 'token')
            if not token then
                token = ARGV[1]
                redis.call('HSET', KEYS[1], 'token', token)
                redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 'M' .. token
            """, String.class);
    private static final DefaultRedisScript<Long> FILL = new DefaultRedisScript<>("""
            if redis.call('HGET', KEYS[1], 'token') == ARGV[1] then
                return redis.call('HSETNX', KEYS[1], 'data', ARGV[2])
            end
            return 0
            """, Long.class);

    // A new invalidation token starts a different load, even while the old query is still running.
    private record Load(String key, String token) {}
    private final ConcurrentHashMap<Load, CompletableFuture<StoreListing>> loading = new ConcurrentHashMap<>();
    private final StringRedisTemplate redis;
    private final ProductRepository products;
    private final ObjectMapper json;
    private final String prefix;
    private final String ttl;
    private volatile long bypassUntil = System.nanoTime();

    public CatalogCache(StringRedisTemplate redis, ProductRepository products, ObjectMapper json,
                        Settings settings, @Value("${catalog.cache.ttl-ms}") long ttlMs) {
        if (ttlMs < 1) throw new IllegalArgumentException("Cache TTL must be positive");
        this.redis = redis;
        this.products = products;
        this.json = json;
        this.prefix = "catalog:" + settings.generation() + ":store:";
        this.ttl = Long.toString(ttlMs);
    }

    public StoreListing products(String store) {
        String key = prefix + store;
        String token = null;
        if (System.nanoTime() - bypassUntil >= 0) {
            try {
                String found = redis.execute(LOOKUP, List.of(key), UUID.randomUUID().toString(), ttl);
                if (found != null && found.startsWith("H")) {
                    return json.readValue(found.substring(1), StoreListing.class);
                }
                if (found != null && found.startsWith("M")) token = found.substring(1);
            } catch (RuntimeException ex) {
                bypass(ex);
            }
        }
        if (token == null) return StoreListing.from(store, products.products(store));

        var load = new Load(key, token);
        var future = new CompletableFuture<StoreListing>();
        var running = loading.putIfAbsent(load, future);
        if (running != null) {
            try {
                return running.join();
            } catch (CompletionException failure) {
                // Preserve the controller's error mapping for failed database reads.
                if (failure.getCause() instanceof RuntimeException cause) throw cause;
                throw failure;
            }
        }
        try {
            var result = StoreListing.from(store, products.products(store));
            try {
                redis.execute(FILL, List.of(key), token, json.writeValueAsString(result));
            } catch (RuntimeException ex) {
                bypass(ex);
            }
            future.complete(result);
            return result;
        } catch (RuntimeException | Error failure) {
            future.completeExceptionally(failure);
            throw failure;
        } finally {
            loading.remove(load, future);
        }
    }

    public void invalidate(Set<String> stores) {
        if (stores.isEmpty() || System.nanoTime() - bypassUntil < 0) return;
        try {
            redis.delete(stores.stream().map(s -> prefix + s).toList());
        } catch (RuntimeException ex) {
            bypass(ex);
        }
    }

    private void bypass(RuntimeException failure) {
        // Wait out the cache TTL on this replica after a failed invalidation.
        bypassUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Long.parseLong(ttl));
        log.warn("Bypassing catalog cache after {}", failure.getClass().getSimpleName());
    }
}
