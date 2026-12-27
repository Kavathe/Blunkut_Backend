package com.blinkut.gateway;

import com.blinkut.gateway.GatewaySettings.Route;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service
public class AdmissionControl {
    private static final Logger log = LoggerFactory.getLogger(AdmissionControl.class);
    private static final DefaultRedisScript<Long> SCRIPT = new DefaultRedisScript<>();
    static {
        SCRIPT.setLocation(new ClassPathResource("admit.lua"));
        SCRIPT.setResultType(Long.class);
    }

    public record Product(String store, String product) {}
    public record Rejection(String code, Long position) {}
    private final StringRedisTemplate redis;
    private final GatewaySettings settings;
    private final MeterRegistry meters;
    private volatile long retryAt = System.nanoTime();

    public AdmissionControl(StringRedisTemplate redis, GatewaySettings settings, MeterRegistry meters) {
        this.redis = redis;
        this.settings = settings;
        this.meters = meters;
    }

    // Null means admitted. A waiting position belongs to the verified subject, never a client-supplied header.
    public Rejection evaluate(Route route, String subject, Product item) {
        if (System.nanoTime() - retryAt < 0) return unavailable(route);
        var policy = settings.routes().get(route);
        String who = subject == null ? "shared" : encode(subject);
        String bucket = "gateway:v1:" + route.name() + ":" + who;
        try {
            Long user = redis.execute(SCRIPT, List.of(bucket), str(policy.rate()), str(policy.burst()));
            if (user == null) return unavailable(route);
            if (user != 0) return new Rejection("RATE_LIMITED", null);
            if (route == Route.RESERVE && item != null && settings.flash(item.product())) {
                // Encoded segments cannot contain dots or braces. All queue keys share a Redis Cluster slot.
                // Inventory selects the store after admission. All nearest requests for this
                // product share one queue. A '*' cannot collide with a Base64URL store ID.
                String scope = item.store() == null ? "*" : encode(item.store());
                String prefix = "gateway:v1:{" + scope + "." + encode(item.product()) + "}:";
                var keys = List.of(prefix + "bucket", prefix + "queue", prefix + "deadlines");
                Long result = redis.execute(SCRIPT, keys, str(settings.flashRate()), str(settings.flashBurst()),
                        who, str(settings.queueCapacity()), str(settings.queueTtlSeconds() * 1000));
                if (result == null) return unavailable(route);
                if (result == -2) return new Rejection("WAITING_ROOM_FULL", null);
                if (result > 0) return new Rejection("WAITING_ROOM", result);
                if (result != 0) return unavailable(route);
            }
            return null;
        } catch (DataAccessException failure) {
            retryAt = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            log.warn("Admission Redis unavailable, cause={}", failure.getClass().getSimpleName());
            return unavailable(route);
        }
    }

    private Rejection unavailable(Route route) {
        meters.counter("gateway.redis.degraded", "route", route.name()).increment();
        // Keep buyer reads and payment callbacks available. Bound expensive operator queries during Redis outages.
        return switch (route) {
            case SETUP, RESERVE, CHECKOUT, RESTOCK -> new Rejection("ADMISSION_UNAVAILABLE", null);
            case CATALOG, ORDER, NOTIFICATIONS, WEBHOOK -> null;
        };
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String str(int value) { return Integer.toString(value); }
}
