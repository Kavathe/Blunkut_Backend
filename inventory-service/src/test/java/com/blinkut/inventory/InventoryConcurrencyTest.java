package com.blinkut.inventory;

import com.blinkut.inventory.entity.Inventory;
import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.repository.InventoryRepository;
import com.blinkut.inventory.service.ReservationService;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "inventory.expiry.enabled=false",
        "spring.flyway.schemas=inventory_test",
        "spring.flyway.default-schema=inventory_test",
        "spring.jpa.properties.hibernate.default_schema=inventory_test"
})
class InventoryConcurrencyTest {
    @Autowired InventoryRepository inventory;
    @Autowired ReservationService reservations;
    @Autowired JdbcTemplate sql;
    @Autowired TransactionTemplate transactions;
    private InventoryId id;

    @BeforeEach
    void seedLastUnit() {
        id = new InventoryId("race-" + UUID.randomUUID(), "P001");
        inventory.saveAndFlush(new Inventory(id, 1));
    }

    @Test
    void stockUpdateRequiresAnExistingTransaction() {
        assertThrows(IllegalTransactionStateException.class, () -> inventory.tryReserve(id, 1));
        assertEquals(1, inventory.findById(id).orElseThrow().available());
    }

    @Test
    void secondBuyerSeesSoldOutAfterFirstCommits() throws Exception {
        competeForLastUnit(false);
    }

    @Test
    void secondBuyerGetsLastUnitAfterFirstRollsBack() throws Exception {
        competeForLastUnit(true);
    }

    private void competeForLastUnit(boolean rollBackFirst) throws Exception {
        var secondPid = new CompletableFuture<Integer>();
        // Independent transactions run on different threads and PostgreSQL sessions.
        try (var worker = Executors.newSingleThreadExecutor()) {
            Future<UUID> second = transactions.execute(first -> {
                int owner = backendPid();
                reservations.reserve(id, "A", 1);
                inventory.flush(); // Hold and event are written, but still uncommitted.

                Future<UUID> attempt = worker.submit(() -> transactions.execute(other -> {
                    sql.execute("set local lock_timeout = '15s'");
                    secondPid.complete(backendPid());
                    return reservations.reserve(id, "B", 1);
                }));

                int waiter = secondPid.orTimeout(10, TimeUnit.SECONDS).join();
                assertNotEquals(owner, waiter);
                awaitPostgresLock(owner, waiter);
                if (rollBackFirst) first.setRollbackOnly();
                return attempt;
            });

            assertNotNull(second);
            if (rollBackFirst) {
                assertNotNull(second.get(20, TimeUnit.SECONDS));
            } else {
                ExecutionException thrown = assertThrows(ExecutionException.class,
                        () -> second.get(20, TimeUnit.SECONDS));
                assertInstanceOf(ReservationService.StockUnavailable.class, thrown.getCause());
            }
        }
        assertSingleWinner(rollBackFirst ? "B" : "A");
    }

    @Test
    void sameProductAtAnotherStoreCanProceedWhileFirstStoreIsLocked() throws Exception {
        InventoryId other = new InventoryId("other-" + UUID.randomUUID(), id.productId());
        inventory.saveAndFlush(new Inventory(other, 1));
        try (var worker = Executors.newSingleThreadExecutor()) {
            transactions.executeWithoutResult(first -> {
                reservations.reserve(id, "A", 1);
                Future<UUID> independent = worker.submit(() -> reservations.reserve(other, "B", 1));
                assertNotNull(assertDoesNotThrow(() -> independent.get(10, TimeUnit.SECONDS)));
                first.setRollbackOnly();
            });
        }
        assertEquals(1, inventory.findById(id).orElseThrow().available());
        assertEquals(0, inventory.findById(other).orElseThrow().available());
    }

    private int backendPid() {
        return sql.queryForObject("select pg_backend_pid()", Integer.class);
    }

    private void awaitPostgresLock(int owner, int waiter) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            Boolean waiting = sql.queryForObject(
                    "select ? = any(pg_blocking_pids(?))", Boolean.class, owner, waiter);
            if (Boolean.TRUE.equals(waiting)) return;
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
        }
        fail("PostgreSQL did not report the second buyer waiting on the first");
    }

    private void assertSingleWinner(String buyer) {
        Inventory stock = inventory.findById(id).orElseThrow();
        assertEquals(0, stock.available());
        assertEquals(1, stock.reserved());
        assertEquals(0, stock.sold());
        assertEquals(1L, stock.version());
        // queryForObject also fails if the query returns zero or multiple rows.
        assertEquals(buyer, sql.queryForObject("""
                select user_id from inventory_test.reservation
                where store_id = ? and product_id = ? and status = 'ACTIVE'
                """, String.class, id.storeId(), id.productId()));
        assertEquals(buyer, sql.queryForObject("""
                select r.user_id from inventory_test.inventory_outbox e
                join inventory_test.reservation r on r.id = e.reservation_id
                where e.store_id = ? and e.product_id = ?
                  and e.inventory_version = 1 and e.available = 0 and e.qty = 1
                """, String.class, id.storeId(), id.productId()));
    }
}
