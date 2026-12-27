package com.blinkut.catalog.projection;

import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class CatalogProjection {
    private final EntityManager em;
    private final ObjectMapper json;

    public CatalogProjection(EntityManager em, ObjectMapper json) {
        this.em = em;
        this.json = json;
    }

    public record Rejected(String topic, int partition, long offset) {}

    // One commit for the inbox, each confirmed sale, the latest seed and current stock.
    // Only the absolute stock snapshot can be reduced to one event per product per poll.
    @Transactional(timeout = 10)
    public Set<String> apply(List<InventorySnapshot> snapshots, List<Rejected> rejected) {
        for (Rejected bad : rejected) {
            em.createNativeQuery("""
                    insert into {h-schema}catalog_rejected (topic, partition_id, record_offset)
                    values (:topic, :partition, :position) on conflict do nothing
                    """).setParameter("topic", bad.topic()).setParameter("partition", bad.partition())
                    .setParameter("position", bad.offset()).executeUpdate();
        }
        if (snapshots.isEmpty()) return Set.of();
        @SuppressWarnings("unchecked")
        List<String> changed = em.createNativeQuery("""
                with incoming as (
                    select distinct on (event_id) *
                    from jsonb_to_recordset(cast(:payload as jsonb)) as e(
                        event_id uuid, store_id text, product_id text,
                        inventory_version bigint, available integer, event_type text,
                        reservation_id uuid, qty integer, occurred_at timestamptz)
                    order by event_id, inventory_version desc
                ), recorded as (
                    insert into {h-schema}catalog_inbox (event_id)
                    select event_id from incoming order by event_id
                    on conflict do nothing returning event_id
                ), accepted as (
                    select incoming.* from incoming join recorded using (event_id)
                ), sold as (
                    insert into {h-schema}catalog_sale
                        (reservation_id, store_id, product_id, inventory_version, occurred_at, qty)
                    select reservation_id, store_id, product_id, inventory_version, occurred_at, qty
                    from accepted where event_type = 'InventoryConfirmed'
                    order by reservation_id
                    on conflict do nothing
                ), seeded as (
                    insert into {h-schema}catalog_restock_baseline as b (store_id, product_id, seed_version)
                    select store_id, product_id, max(inventory_version)
                    from accepted where event_type = 'InventorySeeded'
                    group by store_id, product_id order by store_id, product_id
                    on conflict (store_id, product_id) do update set seed_version = excluded.seed_version
                    where excluded.seed_version > b.seed_version
                ), applied as (
                    insert into {h-schema}catalog_product as p (store_id, product_id, available, inventory_version)
                    select distinct on (store_id, product_id) store_id, product_id, available, inventory_version
                    from accepted
                    order by store_id, product_id, inventory_version desc
                    on conflict (store_id, product_id) do update
                    set available = excluded.available, inventory_version = excluded.inventory_version
                    where excluded.inventory_version > p.inventory_version
                    returning store_id
                ) select distinct store_id from applied
                """, String.class).setParameter("payload", json.writeValueAsString(snapshots)).getResultList();
        return Set.copyOf(changed);
    }
}
