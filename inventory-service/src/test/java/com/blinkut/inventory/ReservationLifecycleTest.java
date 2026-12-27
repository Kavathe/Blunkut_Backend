package com.blinkut.inventory;

import com.blinkut.inventory.entity.Inventory;
import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.entity.Reservation.Status;
import com.blinkut.inventory.repository.InventoryRepository;
import com.blinkut.inventory.service.ReservationService;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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

import static com.blinkut.inventory.entity.Reservation.Status.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "inventory.expiry.enabled=false",
        "spring.flyway.schemas=inventory_test",
        "spring.flyway.default-schema=inventory_test",
        "spring.jpa.properties.hibernate.default_schema=inventory_test"
})
class ReservationLifecycleTest {
    @Autowired InventoryRepository inventory;
    @Autowired ReservationService service;
    @Autowired JdbcTemplate sql;
    @Autowired TransactionTemplate transactions;
    private InventoryId key;
    private UUID hold;

    @BeforeEach
    void reserveTwo() {
        key = new InventoryId("life-" + UUID.randomUUID(), "P001");
        inventory.saveAndFlush(new Inventory(key, 5));
        hold = service.reserve(key, "alice", 2);
    }

    @Test
    void confirmationIsFinalEvenAfterRetries() {
        assertEquals(CONFIRMED, service.confirm(hold, "alice"));
        assertEquals(CONFIRMED, service.confirm(hold, "alice"));
        assertEquals(CONFIRMED, service.release(hold, "alice"));
        assertEquals(CONFIRMED, service.expireIfDue(hold));
        checkState(CONFIRMED, 3, 0, 2, "InventoryConfirmed");
    }

    @Test
    void releaseReturnsUnitsOnlyOnceAndPreventsLateConfirmation() {
        assertEquals(RELEASED, service.release(hold, "alice"));
        assertEquals(RELEASED, service.release(hold, "alice"));
        assertEquals(RELEASED, service.confirm(hold, "alice"));
        checkState(RELEASED, 5, 0, 0, "InventoryReleased");
    }

    @Test
    void earlyExpiryDoesNothingAndLatePaymentCannotSell() {
        assertEquals(ACTIVE, service.expireIfDue(hold));
        checkState(ACTIVE, 3, 2, 0, null);
        makeDue();
        assertEquals(EXPIRED, service.confirm(hold, "alice"));
        assertEquals(EXPIRED, service.expireIfDue(hold));
        checkState(EXPIRED, 5, 0, 0, "InventoryExpired");
    }

    @Test
    void wrongUserAndUnknownHoldHaveNoEffect() {
        assertThrows(ReservationService.ReservationNotFound.class,
                () -> service.confirm(hold, "bob"));
        assertThrows(ReservationService.ReservationNotFound.class,
                () -> service.release(hold, null));
        assertThrows(ReservationService.ReservationNotFound.class,
                () -> service.release(UUID.randomUUID(), "alice"));
        checkState(ACTIVE, 3, 2, 0, null);
    }

    @Test
    void outerRollbackRemovesTerminalEventAndRestoresBothRows() {
        transactions.executeWithoutResult(tx -> {
            assertEquals(CONFIRMED, service.confirm(hold, "alice"));
            inventory.flush();
            checkState(CONFIRMED, 3, 0, 2, "InventoryConfirmed");
            tx.setRollbackOnly();
        });
        checkState(ACTIVE, 3, 2, 0, null);
        assertEquals(RELEASED, service.release(hold, "alice"));
        checkState(RELEASED, 5, 0, 0, "InventoryReleased");
    }

    @Test
    void confirmationWinsAgainstWaitingRelease() throws Exception {
        race(false);
        checkState(CONFIRMED, 3, 0, 2, "InventoryConfirmed");
    }

    @Test
    void expiryWinsAgainstWaitingConfirmation() throws Exception {
        makeDue();
        race(true);
        checkState(EXPIRED, 5, 0, 0, "InventoryExpired");
    }

    @Test
    void otherHoldsOnTheSameProductKeepTheirOwnUnits() {
        UUID second = service.reserve(key, "bob", 3);
        assertEquals(CONFIRMED, service.confirm(hold, "alice"));
        assertEquals(3, inventory.findById(key).orElseThrow().reserved());
        assertEquals(RELEASED, service.release(second, "bob"));
        Inventory stock = inventory.findById(key).orElseThrow();
        assertEquals(3, stock.available());
        assertEquals(0, stock.reserved());
        assertEquals(2, stock.sold());
        assertEquals(4L, stock.version());
        assertEquals(List.of(3, 0, 0, 3), sql.queryForList("""
                select available from inventory_test.inventory_outbox
                where store_id = ? and product_id = ? order by inventory_version
                """, Integer.class, key.storeId(), key.productId()));
    }

    private void makeDue() {
        assertEquals(1, sql.update("""
                update inventory_test.reservation
                set expires_at = clock_timestamp() - interval '1 second' where id = ?
                """, hold));
    }

    // Do not let the winning transaction commit until PostgreSQL reports a real waiter.
    private void race(boolean expiryFirst) throws Exception {
        Status expected = expiryFirst ? EXPIRED : CONFIRMED;
        var pid = new CompletableFuture<Integer>();
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<Status> waiting = transactions.execute(first -> {
                Integer owner = sql.queryForObject("select pg_backend_pid()", Integer.class);
                Status winner = expiryFirst ? service.expireIfDue(hold) : service.confirm(hold, "alice");
                assertEquals(expected, winner);
                Future<Status> other = executor.submit(() -> transactions.execute(second -> {
                    sql.execute("set local lock_timeout = '15s'");
                    pid.complete(sql.queryForObject("select pg_backend_pid()", Integer.class));
                    return expiryFirst ? service.confirm(hold, "alice") : service.release(hold, "alice");
                }));
                int waiter = pid.orTimeout(10, TimeUnit.SECONDS).join();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (System.nanoTime() < deadline) {
                    if (Boolean.TRUE.equals(sql.queryForObject(
                            "select ? = any(pg_blocking_pids(?))", Boolean.class, owner, waiter))) {
                        return other;
                    }
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(25));
                }
                return fail("Expected second command to wait for the reservation row");
            });
            assertNotNull(waiting);
            assertEquals(expected, waiting.get(20, TimeUnit.SECONDS));
        }
    }

    private void checkState(Status status, int available, int reserved, int sold, String terminal) {
        Inventory stock = inventory.findById(key).orElseThrow();
        assertEquals(available, stock.available());
        assertEquals(reserved, stock.reserved());
        assertEquals(sold, stock.sold());
        assertEquals(5, available + reserved + sold);
        assertEquals(terminal == null ? 1L : 2L, stock.version());
        assertEquals(status.name(), sql.queryForObject(
                "select status from inventory_test.reservation where id = ? and version = ?",
                String.class, hold, terminal == null ? 0 : 1));
        List<String> events = sql.queryForList("""
                select event_type from inventory_test.inventory_outbox
                where reservation_id = ? order by inventory_version
                """, String.class, hold);
        assertEquals(terminal == null ? List.of("InventoryReserved")
                : List.of("InventoryReserved", terminal), events);
        assertEquals(Integer.valueOf(available), sql.queryForObject("""
                select available from inventory_test.inventory_outbox
                where reservation_id = ? and inventory_version = ?
                """, Integer.class, hold, stock.version()));
    }
}
