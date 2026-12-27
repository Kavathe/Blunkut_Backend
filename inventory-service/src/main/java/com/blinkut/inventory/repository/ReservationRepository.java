package com.blinkut.inventory.repository;

import com.blinkut.inventory.entity.Reservation;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface ReservationRepository extends Repository<Reservation, UUID> {
    // 1 = this transaction owns the key. 0 = another request already owns it.
    @Transactional(propagation = Propagation.MANDATORY)
    @Modifying
    @Query(value = """
            insert into {h-schema}reservation_request (user_id, idempotency_key, reservation_id, location_fingerprint)
            values (:userId, :requestKey, :reservationId, :fingerprint)
            on conflict (user_id, idempotency_key) do nothing
            """, nativeQuery = true)
    int claimRequest(@Param("userId") String userId, @Param("requestKey") String requestKey,
                     @Param("reservationId") UUID reservationId, @Param("fingerprint") String fingerprint);

    interface PriorHold {
        UUID getId();
        String getStore();
    }

    // Match the original request before ranking current stock. NULL fingerprints are explicit-store calls.
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = """
            select r.id as id, r.store_id as store from {h-schema}reservation_request k
            join {h-schema}reservation r on r.id = k.reservation_id and r.user_id = k.user_id
            where k.user_id = :userId and k.idempotency_key = :requestKey
              and r.product_id = :productId and r.qty = :qty
              and k.location_fingerprint is not distinct from cast(:fingerprint as varchar)
              and r.store_id = coalesce(cast(:storeId as varchar), r.store_id)
            """, nativeQuery = true)
    Optional<PriorHold> findMatchingRequest(@Param("userId") String userId,
                                            @Param("requestKey") String requestKey,
                                            @Param("storeId") String storeId,
                                            @Param("productId") String productId,
                                            @Param("qty") int qty, @Param("fingerprint") String fingerprint);

    // Every terminal command takes this lock before touching the stock row.
    @Transactional(propagation = Propagation.MANDATORY)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from Reservation r where r.id = :id")
    Optional<Reservation> lockById(@Param("id") UUID id);

    // Hibernate expands {h-schema} to the configured schema, including in integration tests.
    // statement_timestamp() gives a stable cutoff for this index scan.
    String DUE = """
            select r.id from {h-schema}reservation r
             where r.status = 'ACTIVE' and r.expires_at <= statement_timestamp()
            """;
    String CLAIM = """
             order by r.expires_at, r.id
             limit 1 for update of r skip locked
            """;

    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = DUE + CLAIM, nativeQuery = true)
    Optional<UUID> claimNextDue();

    // A failed hold stays ACTIVE on rollback. Skip it only for the rest of this pass.
    @Transactional(propagation = Propagation.MANDATORY)
    @Query(value = DUE + " and r.id not in (:failed) " + CLAIM, nativeQuery = true)
    Optional<UUID> claimNextDueSkipping(@Param("failed") Collection<UUID> failed);
}
