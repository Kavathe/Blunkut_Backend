package com.blinkut.inventory.repository;

import com.blinkut.inventory.entity.StoreLocation;
import java.util.Optional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface StoreLocationRepository extends Repository<StoreLocation, String> {
    Optional<StoreLocation> findById(String storeId);

    @Transactional(propagation = Propagation.MANDATORY)
    @Modifying
    @Query(value = """
            insert into {h-schema}store_location (store_id, latitude, longitude)
            values (:store, :lat, :lon)
            on conflict (store_id) do update
              set latitude = excluded.latitude, longitude = excluded.longitude
            """, nativeQuery = true)
    void upsert(@Param("store") String storeId, @Param("lat") double latitude, @Param("lon") double longitude);

    // The haversine term grows monotonically with great-circle distance. No inverse trig is
    // needed for ranking. Wait for the closest row and recheck its available stock under lock.
    // SKIP LOCKED could route a buyer farther away even when the closer store still has stock.
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            select i.store_id
              from {h-schema}inventory i
              join {h-schema}store_location s on s.store_id = i.store_id
             where i.product_id = :product and i.available >= :qty
             order by power(sin(radians(s.latitude - :lat) / 2), 2)
                    + case when abs(s.latitude) = 90 or abs(:lat) = 90 then 0
                           else cos(radians(:lat)) * cos(radians(s.latitude))
                              * power(sin(radians(least(abs(s.longitude - :lon),
                                                      360 - abs(s.longitude - :lon))) / 2), 2)
                      end,
                      i.store_id collate "C"
             limit 1 for update of i
            """, nativeQuery = true)
    Optional<String> lockNearest(@Param("product") String productId, @Param("qty") int quantity,
                                 @Param("lat") double latitude, @Param("lon") double longitude);
}
