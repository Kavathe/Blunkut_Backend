package com.blinkut.inventory;

import com.blinkut.inventory.entity.Inventory;
import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.entity.InventoryOutbox;
import com.blinkut.inventory.entity.Reservation;
import com.blinkut.inventory.repository.InventoryRepository;
import jakarta.persistence.EntityManager;
import org.springframework.dao.DataIntegrityViolationException;
import com.blinkut.inventory.service.ReservationService;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.*;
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
class ReservationServiceTest {
    @Autowired InventoryRepository inventory;
    @Autowired ReservationService reservations;
    @Autowired JdbcTemplate sql;
    @Autowired TransactionTemplate transactions;
    @Autowired EntityManager entityManager;
    private InventoryId id;

    @BeforeEach
    void seedFiveUnits() {
        id = new InventoryId("store-" + UUID.randomUUID(), "P001");
        inventory.saveAndFlush(new Inventory(id, 5));
    }

    @Test
    void twentyBuyersCompeteForFiveUnits() throws Exception {
        int buyers = 20;
        var start = new CyclicBarrier(buyers);
        var results = new ArrayList<Future<Boolean>>();
        try (var executor = Executors.newFixedThreadPool(buyers)) {
            for (int i = 0; i < buyers; i++) {
                String buyer = "buyer-" + i;
                results.add(executor.submit(() -> {
                    start.await(15, TimeUnit.SECONDS);
                    try {
                        reservations.reserve(id, buyer, 1);
                        return true;
                    } catch (ReservationService.StockUnavailable soldOut) {
                        return false;
                    }
                }));
            }
            int successes = 0;
            for (Future<Boolean> result : results) {
                if (result.get(30, TimeUnit.SECONDS)) successes++;
            }
            assertEquals(5, successes);
        }
        assertState(0, 5, 5);
    }

    @Test
    void requestsAreAllOrNothing() {
        reservations.reserve(id, "A", 3);
        assertThrows(ReservationService.StockUnavailable.class, () -> reservations.reserve(id, "B", 3));
        assertThrows(IllegalArgumentException.class, () -> reservations.reserve(id, "C", -1));
        assertState(2, 3, 1);
    }

    @Test
    void rollbackRemovesBothInsertsAndRestoresStock() {
        transactions.executeWithoutResult(tx -> {
            reservations.reserve(id, "A", 2);
            inventory.flush();
            assertState(3, 2, 1);
            tx.setRollbackOnly();
        });
        assertState(5, 0, 0);
    }

    @Test
    void canNavigateFromEventToHoldToStockAfterReload() {
        UUID first = reservations.reserve(id, "A", 2);
        reservations.reserve(id, "B", 1);

        // A new transaction forces Hibernate to reconstruct the associations from the DB.
        transactions.executeWithoutResult(tx -> {
            InventoryOutbox event = entityManager.createQuery("""
                    select e from InventoryOutbox e where e.reservation.id = :id
                    """, InventoryOutbox.class)
                    .setParameter("id", first).getSingleResult();
            Reservation hold = event.reservation();
            assertEquals(first, hold.id());
            assertEquals("A", hold.userId());
            assertEquals(Reservation.Status.ACTIVE, hold.status());
            assertEquals(0L, hold.version());
            assertEquals(2, hold.qty());
            assertEquals(id, hold.inventory().id());
            assertEquals(id, event.inventoryId());
            assertEquals("InventoryReserved", event.eventType());
            assertEquals(hold.qty(), event.qty());
            assertNull(event.publishedAt());
            assertTrue(hold.expiresAt().isAfter(event.occurredAt()));
            assertEquals(3, event.available());             // First event snapshot
            assertEquals(1L, event.inventoryVersion());
            assertEquals(2, hold.inventory().available());  // Live stock after second hold
            assertEquals(2L, hold.inventory().version());
        });
    }

    @Test
    void databaseRejectsMismatchedEventDetails() {
        UUID hold = reservations.reserve(id, "A", 2);
        // Bypass the entity factory to exercise the database guard independently.
        for (String change : new String[]{"store_id = 'wrong'", "product_id = 'wrong'", "qty = 3"}) {
            assertThrows(DataIntegrityViolationException.class, () ->
                    sql.update("update inventory_test.inventory_outbox set " + change
                            + " where reservation_id = ?", hold));
        }
        assertState(3, 2, 1);
    }

    private void assertState(int available, int reserved, int events) {
        Inventory stock = inventory.findById(id).orElseThrow();
        assertEquals(available, stock.available());
        assertEquals(reserved, stock.reserved());
        assertEquals(stock.total(), stock.available() + stock.reserved() + stock.sold());
        assertEquals(events, stock.version());
        for (String table : new String[]{"reservation", "inventory_outbox"}) {
            int count = sql.queryForObject("select count(*) from inventory_test." + table
                    + " where store_id = ? and product_id = ?", Integer.class, id.storeId(), id.productId());
            assertEquals(events, count, table);
        }
    }
}
