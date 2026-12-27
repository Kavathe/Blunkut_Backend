package com.blinkut.inventory;

import com.blinkut.inventory.entity.Inventory;
import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.entity.Reservation.Status;
import com.blinkut.inventory.repository.InventoryRepository;
import com.blinkut.inventory.service.ReservationService;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "inventory.expiry.enabled=false",
        "spring.flyway.schemas=inventory_test",
        "spring.flyway.default-schema=inventory_test",
        "spring.jpa.properties.hibernate.default_schema=inventory_test"
})
class ReservationIdempotencyTest {
    @Autowired InventoryRepository inventory;
    @Autowired ReservationService service;
    @Autowired JdbcTemplate sql;
    @Autowired TransactionTemplate transactions;

    private final InventoryId id = new InventoryId("retry-" + UUID.randomUUID(), "P001");
    private final String buyer = UUID.randomUUID().toString();
    private final String key = "cart-1";

    @BeforeEach
    void seed() {
        inventory.saveAndFlush(new Inventory(id, 5));
    }

    @Test
    void retryAfterTakingAllStockKeepsIdAndDeadline() {
        UUID first = service.reserve(id, buyer, 5, key);
        OffsetDateTime original = deadline(first);
        assertEquals(first, service.reserve(id, buyer, 5, key));
        assertEquals(original, deadline(first));
        assertSingleAllocation(first);
    }

    @Test
    void changedQuantityStoreOrProductConflictsBeforeCheckingStock() {
        UUID first = service.reserve(id, buyer, 5, key);
        assertThrows(ReservationService.IdempotencyConflict.class,
                () -> service.reserve(id, buyer, 4, key));
        assertThrows(ReservationService.IdempotencyConflict.class,
                () -> service.reserve(new InventoryId("other", id.productId()), buyer, 5, key));
        assertThrows(ReservationService.IdempotencyConflict.class,
                () -> service.reserve(new InventoryId(id.storeId(), "P002"), buyer, 5, key));
        assertEquals(first, service.reserve(id, buyer, 5, key));
        assertSingleAllocation(first);
    }

    @Test
    void usersHaveIndependentKeysAndUnkeyedRequestsStayIndependent() {
        String other = UUID.randomUUID().toString();
        var ids = new HashSet<UUID>();
        ids.add(service.reserve(id, buyer, 1, key));
        UUID second = service.reserve(id, other, 1, key);
        ids.add(second);
        ids.add(service.reserve(id, buyer, 1, "Cart-1"));
        ids.add(service.reserve(id, buyer, 1));
        ids.add(service.reserve(id, buyer, 1, null));
        assertEquals(5, ids.size());
        assertEquals(second, service.reserve(id, other, 1, key));
        assertEquals(2, requestCount());
        assertEquals(5, inventory.findById(id).orElseThrow().reserved());
    }

    @Test
    void invalidKeysDoNotTouchStock() {
        for (String invalid : new String[]{"", "  ", "x".repeat(129)}) {
            assertThrows(IllegalArgumentException.class, () -> service.reserve(id, buyer, 1, invalid));
        }
        assertEquals(0, requestCount());
        assertEquals(0L, inventory.findById(id).orElseThrow().version());
        String longest = "x".repeat(128);
        assertEquals(service.reserve(id, buyer, 1, longest), service.reserve(id, buyer, 1, longest));
    }

    @Test
    void terminalHoldsAreNeverReopenedByRetries() {
        UUID released = service.reserve(id, buyer, 1, "release");
        assertEquals(Status.RELEASED, service.release(released, buyer));
        UUID expired = service.reserve(id, buyer, 1, "expire");
        sql.update("update inventory_test.reservation set expires_at = clock_timestamp() where id = ?", expired);
        assertEquals(Status.EXPIRED, service.expireIfDue(expired));
        UUID confirmed = service.reserve(id, buyer, 1, "confirm");
        assertEquals(Status.CONFIRMED, service.confirm(confirmed, buyer));

        assertEquals(released, service.reserve(id, buyer, 1, "release"));
        assertEquals(expired, service.reserve(id, buyer, 1, "expire"));
        assertEquals(confirmed, service.reserve(id, buyer, 1, "confirm"));
        Inventory stock = inventory.findById(id).orElseThrow();
        assertEquals(4, stock.available());
        assertEquals(0, stock.reserved());
        assertEquals(1, stock.sold());
        assertEquals(6L, stock.version());
        assertEquals(6, eventCount());
    }

    @Test
    void soldOutDoesNotConsumeTheKey() {
        UUID other = service.reserve(id, buyer, 5);
        assertThrows(ReservationService.StockUnavailable.class, () -> service.reserve(id, buyer, 5, key));
        assertEquals(0, requestCount());
        service.release(other, buyer);
        UUID retry = service.reserve(id, buyer, 5, key);
        assertNotEquals(other, retry);
        assertEquals(retry, service.reserve(id, buyer, 5, key));
        assertEquals(1, requestCount());
        assertEquals(3, eventCount());
    }

    @Test
    void twentyConcurrentCallsReturnOneId() throws Exception {
        var start = new CyclicBarrier(20);
        var results = new ArrayList<Future<UUID>>();
        try (var pool = Executors.newFixedThreadPool(start.getParties())) {
            for (int i = 0; i < start.getParties(); i++) {
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return service.reserve(id, buyer, 5, key);
                }));
            }
            UUID first = results.getFirst().get(20, TimeUnit.SECONDS);
            for (var result : results) assertEquals(first, result.get(20, TimeUnit.SECONDS));
            assertSingleAllocation(first);
        }
    }

    @Test
    void waitingRetryReadsTheWinnersCommittedId() throws Exception {
        race(false);
    }

    @Test
    void waitingRetryCanClaimKeyAfterWinnerRollsBack() throws Exception {
        race(true);
    }

    private void race(boolean rollback) throws Exception {
        var secondPid = new CompletableFuture<Integer>();
        record Attempts(UUID firstId, Future<UUID> retry) {}
        try (var worker = Executors.newSingleThreadExecutor()) {
            Attempts attempts = transactions.execute(first -> {
                int owner = sql.queryForObject("select pg_backend_pid()", Integer.class);
                UUID firstId = service.reserve(id, buyer, 5, key);
                inventory.flush();
                Future<UUID> attempt = worker.submit(() -> transactions.execute(second -> {
                    sql.execute("set local lock_timeout = '15s'");
                    secondPid.complete(sql.queryForObject("select pg_backend_pid()", Integer.class));
                    return service.reserve(id, buyer, 5, key);
                }));
                int waiter = secondPid.orTimeout(10, TimeUnit.SECONDS).join();
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (!Boolean.TRUE.equals(sql.queryForObject(
                        "select ? = any(pg_blocking_pids(?))", Boolean.class, owner, waiter))) {
                    if (System.nanoTime() >= limit) fail("Expected a blocked retry");
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
                }
                if (rollback) first.setRollbackOnly();
                return new Attempts(firstId, attempt);
            });
            assertNotNull(attempts);
            UUID committed = attempts.retry().get(20, TimeUnit.SECONDS);
            if (rollback) assertNotEquals(attempts.firstId(), committed);
            else assertEquals(attempts.firstId(), committed);
            assertSingleAllocation(committed);
        }
    }

    private OffsetDateTime deadline(UUID hold) {
        return sql.queryForObject("select expires_at from inventory_test.reservation where id = ?",
                OffsetDateTime.class, hold);
    }

    private int requestCount() {
        return sql.queryForObject("select count(*) from inventory_test.reservation_request where user_id = ?",
                Integer.class, buyer);
    }

    private int eventCount() {
        return sql.queryForObject("select count(*) from inventory_test.inventory_outbox where store_id = ?",
                Integer.class, id.storeId());
    }

    private void assertSingleAllocation(UUID expected) {
        Inventory stock = inventory.findById(id).orElseThrow();
        assertEquals(0, stock.available());
        assertEquals(5, stock.reserved());
        assertEquals(1L, stock.version());
        assertEquals(1, requestCount());
        assertEquals(1, eventCount());
        assertEquals(expected, sql.queryForObject(
                "select id from inventory_test.reservation where store_id = ?", UUID.class, id.storeId()));
        assertEquals(expected, sql.queryForObject("""
                select k.reservation_id from inventory_test.reservation_request k
                join inventory_test.inventory_outbox e on e.reservation_id = k.reservation_id
                where k.user_id = ? and k.idempotency_key = ? and e.event_type = 'InventoryReserved'
                """, UUID.class, buyer, key));
    }
}
