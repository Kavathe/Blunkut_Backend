package com.blinkut.gateway;

import com.blinkut.gateway.AdmissionControl.Product;
import com.blinkut.gateway.AdmissionControl.Rejection;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import static com.blinkut.gateway.GatewaySettings.Route.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "gateway.jwt-key=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "gateway.flash-products=HOT", "gateway.flash-rate=1", "gateway.flash-burst=1",
        "gateway.queue-capacity=2", "gateway.queue-ttl-seconds=2",
        "gateway.routes.checkout.rate=1", "gateway.routes.checkout.burst=2",
        "spring.data.redis.timeout=2s"
})
class AdmissionControlTest {
    @Autowired AdmissionControl gate;
    @Autowired GatewaySettings settings;
    @Autowired StringRedisTemplate redis;
    @Autowired MeterRegistry meters;

    private final String store = UUID.randomUUID().toString();
    private final Product hot = new Product(store, "HOT");

    @Test
    void retriesKeepPositionAndNewcomersCannotBypassTheFirstWaiter() throws Exception {
        assertNull(gate.evaluate(RESERVE, "first-" + store, hot));
        var first = new Rejection("WAITING_ROOM", 1L);
        var second = new Rejection("WAITING_ROOM", 2L);
        assertEquals(first, gate.evaluate(RESERVE, "a-" + store, hot));
        assertEquals(second, gate.evaluate(RESERVE, "b-" + store, hot));
        assertEquals(first, gate.evaluate(RESERVE, "a-" + store, hot));
        assertEquals("WAITING_ROOM_FULL", gate.evaluate(RESERVE, "c-" + store, hot).code());
        Thread.sleep(1100);
        assertEquals(second, gate.evaluate(RESERVE, "b-" + store, hot));
        assertNull(gate.evaluate(RESERVE, "a-" + store, hot));
        assertEquals(first, gate.evaluate(RESERVE, "b-" + store, hot));
        assertNull(gate.evaluate(RESERVE, "c-" + store, new Product(store + "-other", "HOT")));
        assertNull(gate.evaluate(RESERVE, "b-" + store, new Product(store, "NORMAL")));
    }

    @Test
    void abandonedPositionExpiresEvenIfTheNextBuyerKeepsPolling() throws Exception {
        assertNull(gate.evaluate(RESERVE, "first-" + store, hot));
        assertEquals(1L, gate.evaluate(RESERVE, "gone-" + store, hot).position());
        assertEquals(2L, gate.evaluate(RESERVE, "active-" + store, hot).position());
        Thread.sleep(1150);
        assertEquals(2L, gate.evaluate(RESERVE, "active-" + store, hot).position());
        Thread.sleep(1100);
        assertNull(gate.evaluate(RESERVE, "active-" + store, hot));
    }

    @Test
    void twoInstancesContendForTheSameBurstAndRefill() throws Exception {
        var replica = new AdmissionControl(redis, settings, meters);
        assertNull(gate.evaluate(ORDER, store, null)); // Warm up Redis transport.
        try (var pool = Executors.newFixedThreadPool(12)) {
            var tasks = IntStream.range(0, 24).mapToObj(i ->
                    pool.submit(() -> (i % 2 == 0 ? replica : gate).evaluate(CHECKOUT, store, null))).toList();
            int admitted = 0;
            for (var task : tasks) {
                var result = task.get(5, TimeUnit.SECONDS);
                if (result == null) admitted++;
                else assertEquals("RATE_LIMITED", result.code());
            }
            assertEquals(2, admitted);
        }
        assertNull(replica.evaluate(CATALOG, store, null));
        assertNull(replica.evaluate(CHECKOUT, store + "-other", null));
        Thread.sleep(1100);
        assertNull(replica.evaluate(CHECKOUT, store, null));
        assertEquals("RATE_LIMITED", gate.evaluate(CHECKOUT, store, null).code());
    }

    @Test
    void simultaneousBuyersCannotExceedTheProductBudgetOrRoomSize() throws Exception {
        var replica = new AdmissionControl(redis, settings, meters);
        assertNull(gate.evaluate(ORDER, store, null));
        try (var pool = Executors.newFixedThreadPool(12)) {
            var tasks = IntStream.range(0, 24).mapToObj(i ->
                    pool.submit(() -> (i % 2 == 0 ? gate : replica).evaluate(RESERVE, store + i, hot))).toList();
            int admitted = 0, queued = 0, full = 0;
            for (var task : tasks) {
                var result = task.get(5, TimeUnit.SECONDS);
                if (result == null) admitted++;
                else if (result.code().equals("WAITING_ROOM")) queued++;
                else if (result.code().equals("WAITING_ROOM_FULL")) full++;
            }
            assertEquals(List.of(1, 2, 21), List.of(admitted, queued, full));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void redisFailureDoesNotBlockReadingOrPaymentReconciliation() {
        var down = mock(StringRedisTemplate.class);
        when(down.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new RedisConnectionFailureException("offline"));
        var outage = new AdmissionControl(down, settings, meters);
        for (var route : List.of(RESERVE, CHECKOUT, SETUP, RESTOCK)) {
            assertEquals("ADMISSION_UNAVAILABLE", outage.evaluate(route, store, hot).code());
        }
        for (var route : List.of(CATALOG, ORDER, NOTIFICATIONS, WEBHOOK)) {
            assertNull(outage.evaluate(route, store, null));
        }
    }
}
