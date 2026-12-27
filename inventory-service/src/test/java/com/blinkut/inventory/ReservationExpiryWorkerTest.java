package com.blinkut.inventory;

import com.blinkut.inventory.entity.Inventory;
import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.repository.InventoryRepository;
import com.blinkut.inventory.repository.ReservationRepository;
import com.blinkut.inventory.service.ReservationExpiryWorker;
import com.blinkut.inventory.service.ReservationService;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import static com.blinkut.inventory.entity.Reservation.Status.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.schemas=inventory_worker_test",
        "spring.flyway.default-schema=inventory_worker_test",
        "spring.jpa.properties.hibernate.default_schema=inventory_worker_test",
        "inventory.expiry.enabled=true",
        "inventory.expiry.initial-delay-ms=3600000",
        "inventory.expiry.batch-size=2"
})
class ReservationExpiryWorkerTest {
    @Autowired InventoryRepository inventory;
    @Autowired ReservationRepository holds;
    @Autowired ReservationService service;
    @Autowired ReservationExpiryWorker worker;
    @Autowired TransactionTemplate transactions;
    @Autowired JdbcTemplate sql;

    private record Fixture(InventoryId key, UUID id) {}

    @BeforeEach
    void cleanWorkerFixtures() {
        // Only this test class uses this schema and store prefix. Other schemas remain untouched.
        for (String table : new String[]{"inventory_outbox", "reservation", "inventory"}) {
            sql.update("delete from inventory_worker_test." + table + " where store_id like 'expiry-%'");
        }
    }

    private Fixture reserve() {
        InventoryId key = new InventoryId("expiry-" + UUID.randomUUID(), "P1");
        inventory.saveAndFlush(new Inventory(key, 5));
        return new Fixture(key, service.reserve(key, "alice", 2));
    }

    private Fixture due(int secondsAgo) {
        Fixture row = reserve();
        assertEquals(1, sql.update("""
                update inventory_worker_test.reservation
                set expires_at = clock_timestamp() - make_interval(secs => ?)
                where id = ?
                """, secondsAgo, row.id()));
        return row;
    }

    @Test
    void onlyActiveDueHoldsExpireAndRepeatedPollsAreSafe() {
        Fixture fresh = reserve();
        Fixture sold = reserve();
        Fixture released = reserve();
        assertEquals(CONFIRMED, service.confirm(sold.id(), "alice"));
        assertEquals(RELEASED, service.release(released.id(), "alice"));
        sql.update("""
                update inventory_worker_test.reservation set expires_at = clock_timestamp() - interval '1 minute'
                where id in (?, ?)
                """, sold.id(), released.id());
        Fixture overdue = due(20);
        assertEquals(1, worker.runOnce());
        assertEquals(0, worker.runOnce());
        assertEquals(EXPIRED, service.confirm(overdue.id(), "alice"));
        assertExpired(overdue);
        assertActive(fresh);
        assertEquals(2, inventory.findById(sold.key()).orElseThrow().sold());
        assertEquals(RELEASED, service.release(released.id(), "alice"));
    }

    @Test
    void onePassRespectsBatchLimitAndOldestFirst() {
        Fixture oldest = due(300);
        Fixture middle = due(200);
        Fixture newest = due(100);
        assertEquals(2, worker.runOnce());
        assertExpired(oldest);
        assertExpired(middle);
        assertActive(newest);
        assertEquals(1, worker.runOnce());
        assertExpired(newest);
    }

    @Test
    void otherReplicaSkipsLockedClaimThenRecoversItAfterRollback() {
        Fixture claimed = due(300);
        Fixture next = due(100);
        try (var other = Executors.newSingleThreadExecutor()) {
            transactions.executeWithoutResult(tx -> {
                assertEquals(claimed.id(), holds.claimNextDue().orElseThrow());
                var run = other.submit(worker::runOnce);
                // The first transaction still owns its lock when the other one finishes.
                int processed = assertDoesNotThrow(() -> run.get(10, TimeUnit.SECONDS));
                assertEquals(1, processed);
                assertExpired(next);
                tx.setRollbackOnly();
            });
        }
        assertActive(claimed);
        assertEquals(1, worker.runOnce());
        assertExpired(claimed);
        assertEquals(0, worker.runOnce());
    }

    @Test
    void concurrentPollsProduceOneExpiryPerHold() throws Exception {
        Fixture a = due(120);
        Fixture b = due(90);
        Fixture c = due(60);
        Fixture d = due(30);
        var barrier = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.Callable<Integer> poll = () -> {
            barrier.await(10, TimeUnit.SECONDS);
            return worker.runOnce();
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(poll);
            var second = pool.submit(poll);
            assertEquals(4, first.get(20, TimeUnit.SECONDS) + second.get(20, TimeUnit.SECONDS));
        }
        for (Fixture row : new Fixture[]{a, b, c, d}) assertExpired(row);
        assertEquals(0, worker.runOnce());
    }

    @Test
    void failedEventInsertRollsBackOneHoldAndDoesNotStarveTheNext() {
        Fixture bad = due(300);
        Fixture healthy = due(60);
        UUID blocker = UUID.randomUUID();
        // Force the real unique version constraint to fail on the first expiry event.
        sql.update("""
                insert into inventory_worker_test.inventory_outbox
                (event_id,event_type,store_id,product_id,inventory_version,reservation_id,qty,available,occurred_at)
                select ?, 'TestBlocker',store_id,product_id,2,id,qty,3,clock_timestamp()
                  from inventory_worker_test.reservation where id=?
                """, blocker, bad.id());
        assertEquals(1, worker.runOnce());
        assertActive(bad);
        assertExpired(healthy);
        sql.update("delete from inventory_worker_test.inventory_outbox where event_id = ?", blocker);
        assertEquals(1, worker.runOnce());
        assertExpired(bad);
    }

    private void assertActive(Fixture row) {
        Inventory stock = inventory.findById(row.key()).orElseThrow();
        assertEquals(3, stock.available());
        assertEquals(2, stock.reserved());
        assertEquals(1L, stock.version());
        assertEquals("ACTIVE", status(row));
        assertEquals(0, expiryEvents(row));
    }

    private void assertExpired(Fixture row) {
        Inventory stock = inventory.findById(row.key()).orElseThrow();
        assertEquals(5, stock.available());
        assertEquals(0, stock.reserved());
        assertEquals(0, stock.sold());
        assertEquals(2L, stock.version());
        assertEquals("EXPIRED", status(row));
        assertEquals(1, expiryEvents(row));
    }

    private String status(Fixture row) {
        return sql.queryForObject("select status from inventory_worker_test.reservation where id = ?",
                String.class, row.id());
    }

    private int expiryEvents(Fixture row) {
        return sql.queryForObject("""
                select count(*) from inventory_worker_test.inventory_outbox
                where reservation_id = ? and event_type = 'InventoryExpired'
                  and inventory_version = 2 and available = 5 and qty = 2
                """, Integer.class, row.id());
    }
}
