package com.blinkut.catalog.read;

import java.time.Instant;
import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface ProductRepository extends Repository<CatalogProduct, CatalogProduct.Key> {
    @Transactional(readOnly = true)
    @Query("select p from CatalogProduct p where p.id.storeId = :store order by p.id.productId")
    List<CatalogProduct> products(@Param("store") String storeId);

    interface StockAndSales {
        String getProductId();
        int getAvailable();
        long getInventoryVersion();
        long getUnitsSold();
    }

    // One statement sees stock and its sales in the same committed PostgreSQL snapshot.
    @Transactional(readOnly = true, timeout = 3)
    @Query(value = """
            with recent as (
                select s.product_id, sum(s.qty) as sold
                from {h-schema}catalog_sale s
                left join {h-schema}catalog_restock_baseline b
                  on b.store_id = s.store_id and b.product_id = s.product_id
                where s.store_id = :store and s.occurred_at > :since and s.occurred_at <= :asOf
                  and (b.seed_version is null or s.inventory_version > b.seed_version)
                group by s.product_id
            )
            select p.product_id as "productId", p.available as available,
                   p.inventory_version as "inventoryVersion", coalesce(r.sold, 0) as "unitsSold"
            from {h-schema}catalog_product p left join recent r on r.product_id = p.product_id
            where p.store_id = :store
            """, nativeQuery = true)
    List<StockAndSales> stockAndSales(@Param("store") String storeId,
                                      @Param("since") Instant since, @Param("asOf") Instant asOf);
}
