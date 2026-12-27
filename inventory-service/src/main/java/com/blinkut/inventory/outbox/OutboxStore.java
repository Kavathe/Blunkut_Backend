package com.blinkut.inventory.outbox;

import com.blinkut.inventory.entity.InventoryOutbox;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, timeout = 5)
public class OutboxStore {
    private final EntityManager em;

    public OutboxStore(EntityManager em) {
        this.em = em;
    }

    /**
     * Claim only a product's oldest unpublished version and its ordered successors.
     * The anti-join includes locked, leased and backed-off rows. SKIP LOCKED alone
     * would let another publisher bypass a failed version of the same product.
     */
    public List<InventoryEvent> claim(UUID owner, int size, int leaseSeconds) {
        var query = em.createNativeQuery("""
                with head as (
                    select e.store_id, e.product_id
                    from {h-schema}inventory_outbox e
                    where e.published_at is null and e.ready_at <= statement_timestamp()
                      and not exists (
                        select 1 from {h-schema}inventory_outbox older
                        where older.store_id = e.store_id and older.product_id = e.product_id
                          and older.published_at is null and older.inventory_version < e.inventory_version
                      )
                    order by e.ready_at, e.occurred_at, e.event_id
                    limit 1 for update of e skip locked
                ), batch as (
                    select e.event_id
                    from {h-schema}inventory_outbox e join head using (store_id, product_id)
                    where e.published_at is null
                    order by e.inventory_version limit :size
                ), claimed as (
                    update {h-schema}inventory_outbox e
                    set claim_id = :owner, attempts = attempts + 1,
                        ready_at = clock_timestamp() + :lease * interval '1 second'
                    from batch where e.event_id = batch.event_id and e.published_at is null
                    returning e.*
                )
                select * from claimed order by inventory_version
                """, InventoryOutbox.class);
        @SuppressWarnings("unchecked")
        List<InventoryOutbox> rows = query.setParameter("size", size)
                .setParameter("owner", owner).setParameter("lease", leaseSeconds).getResultList();
        var ids = em.getEntityManagerFactory().getPersistenceUnitUtil();
        return rows.stream().map(row -> InventoryEvent.from(row, row.reservation() == null
                ? null : (UUID) ids.getIdentifier(row.reservation()))).toList();
    }

    public int published(UUID owner) {
        return em.createNativeQuery("""
                update {h-schema}inventory_outbox
                set published_at = clock_timestamp(), claim_id = null, ready_at = null
                where claim_id = :owner and published_at is null
                """).setParameter("owner", owner).executeUpdate();
    }

    public int retry(UUID owner) {
        return em.createNativeQuery("""
                update {h-schema}inventory_outbox
                set claim_id = null, ready_at = clock_timestamp()
                    + least(60, power(2, least(attempts - 1, 6))) * interval '1 second'
                where claim_id = :owner and published_at is null
                """).setParameter("owner", owner).executeUpdate();
    }
}
