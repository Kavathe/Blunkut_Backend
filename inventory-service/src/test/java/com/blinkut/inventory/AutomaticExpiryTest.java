package com.blinkut.inventory;

import com.blinkut.inventory.entity.Inventory;
import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.repository.InventoryRepository;
import com.blinkut.inventory.service.ReservationService;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.schemas=inventory_schedule_test",
        "spring.flyway.default-schema=inventory_schedule_test",
        "spring.jpa.properties.hibernate.default_schema=inventory_schedule_test",
        "inventory.expiry.enabled=true",
        "inventory.expiry.initial-delay-ms=100",
        "inventory.expiry.delay-ms=100",
        "inventory.reservation-ttl=500ms"
})
class AutomaticExpiryTest {
    @Autowired InventoryRepository inventory;
    @Autowired ReservationService service;
    @Autowired JdbcTemplate sql;

    @Test
    void unattendedHoldExpiresWithoutAnExplicitWorkerCall() throws InterruptedException {
        var id = new InventoryId("schedule-" + UUID.randomUUID(), "P1");
        inventory.saveAndFlush(new Inventory(id, 1));
        UUID hold = service.reserve(id, "alice", 1);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            String state = sql.queryForObject(
                    "select status from inventory_schedule_test.reservation where id = ?",
                    String.class, hold);
            if ("EXPIRED".equals(state)) {
                Inventory restored = inventory.findById(id).orElseThrow();
                assertEquals(1, restored.available());
                assertEquals(0, restored.reserved());
                assertEquals(2L, restored.version());
                assertEquals(Boolean.TRUE, sql.queryForObject("""
                        select e.occurred_at >= r.expires_at
                        from inventory_schedule_test.inventory_outbox e
                        join inventory_schedule_test.reservation r on r.id = e.reservation_id
                        where r.id = ? and e.event_type = 'InventoryExpired'
                        """, Boolean.class, hold));
                return;
            }
            Thread.sleep(50);
        }
        fail("Scheduled worker did not expire the hold within 15 seconds");
    }
}
