package com.blinkut.inventory.repository;

import com.blinkut.inventory.entity.Inventory;
import com.blinkut.inventory.entity.InventoryId;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface InventoryRepository extends JpaRepository<Inventory, InventoryId> {
    /**
     * Moves the full quantity or leaves the row untouched. Returns 1 or 0.
     * The caller must own the transaction that also persists the hold and event.
     * Bulk JPQL bypasses dirty checking, so advance the stock version explicitly
     * and discard stale managed objects before reloading the updated row.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
        update Inventory i
           set i.available = i.available - :qty,
               i.reserved = i.reserved + :qty,
               i.version = i.version + 1
         where i.id = :id and :qty > 0 and i.available >= :qty
        """)
    int tryReserve(@Param("id") InventoryId id, @Param("qty") int qty);

    default int seedForEvaluation(String storeId, String productId, int stock, UUID eventId) {
        return seedWithCorrelation(storeId, productId, stock, eventId,
                com.blinkut.inventory.RequestTelemetry.currentId());
    }

    // A fixture is a new stock baseline. Keep version ordering and never overwrite active holds.
    // The insert count is zero if a competing reservation owns any units.
    @Transactional(timeout = 5)
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query(value = """
        with seeded as (
            insert into {h-schema}inventory as i
                (store_id, product_id, total, available, reserved, sold, version)
            values (:storeId, :productId, :stock, :stock, 0, 0, 0)
            on conflict (store_id, product_id) do update
                set total = excluded.total, available = excluded.available,
                    sold = 0, version = i.version + 1
                where i.reserved = 0
            returning store_id, product_id, available, version
        )
        insert into {h-schema}inventory_outbox
            (event_id, event_type, store_id, product_id, inventory_version, qty, available, occurred_at, correlation_id)
        select :eventId, 'InventorySeeded', store_id, product_id, version,
               available, available, clock_timestamp(), :correlation from seeded
        """, nativeQuery = true)
    int seedWithCorrelation(@Param("storeId") String storeId, @Param("productId") String productId,
                          @Param("stock") int stock, @Param("eventId") UUID eventId,
                          @Param("correlation") String correlation);
}
