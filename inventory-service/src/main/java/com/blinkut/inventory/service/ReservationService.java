package com.blinkut.inventory.service;

import com.blinkut.inventory.entity.GeoPoint;
import com.blinkut.inventory.entity.Inventory;
import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.entity.InventoryOutbox;
import com.blinkut.inventory.entity.Reservation;
import com.blinkut.inventory.repository.InventoryRepository;
import com.blinkut.inventory.repository.ReservationRepository;
import com.blinkut.inventory.repository.StoreLocationRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED,
               timeoutString = "${inventory.reservation-timeout-seconds:5}")
public class ReservationService {
    public record Assignment(UUID reservationId, String storeId) {}

    private final StoreLocationRepository locations;
    private final ReservationRepository holds;
    private final InventoryRepository inventory;
    private final EntityManager entityManager;
    private final Duration ttl;

    public ReservationService(InventoryRepository inventory, ReservationRepository holds,
                              StoreLocationRepository locations, EntityManager entityManager,
                              @Value("${inventory.reservation-ttl}") Duration ttl) {
        if (ttl.isNegative() || ttl.isZero()) throw new IllegalArgumentException("TTL must be positive");
        this.locations = locations;
        this.holds = holds;
        this.inventory = inventory;
        this.entityManager = entityManager;
        this.ttl = ttl;
    }

    public UUID reserve(InventoryId id, String userId, int qty) {
        return reserve(id, userId, qty, null);
    }

    /** A null key starts a fresh request. Scope each supplied key to the authenticated buyer. */
    public UUID reserve(InventoryId id, String userId, int qty, String idempotencyKey) {
        if (id == null) throw new IllegalArgumentException("Inventory ID is required");
        return book(id.storeId(), id.productId(), null, userId, qty, idempotencyKey).reservationId();
    }

    public Assignment reserveNearest(String productId, GeoPoint location, String userId, int qty, String key) {
        if (location == null || productId == null || productId.isBlank() || productId.length() > 64) {
            throw new IllegalArgumentException("A product and delivery location are required");
        }
        return book(null, productId, location, userId, qty, key);
    }

    private Assignment book(String storeId, String productId, GeoPoint location, String userId,
                            int qty, String idempotencyKey) {
        if (userId == null || userId.isBlank() || userId.length() > 128 || qty <= 0) {
            throw new IllegalArgumentException("A valid buyer and positive quantity are required");
        }

        UUID reservationId = UUID.randomUUID();
        if (idempotencyKey != null) {
            if (idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
                throw new IllegalArgumentException("A nonblank key of up to 128 characters is required");
            }
            String fingerprint = location == null ? null : fingerprint(location, userId, idempotencyKey);
            if (holds.claimRequest(userId, idempotencyKey, reservationId, fingerprint) == 0) {
                // Replay the original store even when another store has since restocked.
                var prior = holds.findMatchingRequest(userId, idempotencyKey, storeId, productId, qty, fingerprint)
                        .orElseThrow(IdempotencyConflict::new);
                return new Assignment(prior.getId(), prior.getStore());
            }
        }

        if (location != null) {
            storeId = locations.lockNearest(productId, qty, location.latitude(), location.longitude())
                    .orElseThrow(StockUnavailable::new);
        }
        InventoryId id = new InventoryId(storeId, productId);
        // PostgreSQL checks stock and changes both counters in one statement.
        // Timeouts and database failures propagate. Only a zero count means unavailable.
        int updated = inventory.tryReserve(id, qty);
        if (updated == 0) throw new StockUnavailable();
        if (updated != 1) throw new IllegalStateException("Expected one inventory row");

        // The update holds the row lock until commit. This read gets our new version.
        Inventory stock = inventory.findById(id).orElseThrow();
        Instant now = databaseNow();
        Reservation hold = new Reservation(reservationId, stock, userId, qty, now.plus(ttl));
        entityManager.persist(hold);
        entityManager.persist(InventoryOutbox.reserved(hold, now));
        return new Assignment(hold.id(), storeId);
    }

    // No raw delivery coordinates in the request table, logs or Kafka events.
    private static String fingerprint(GeoPoint point, String buyer, String key) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            String value = buyer + "|" + key + "|" + point.latitude() + "|" + point.longitude();
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    /** Snapshot for admission only. A later confirmation rechecks the TTL under lock. */
    public Reservation.Status check(UUID id, String userId) {
        Reservation hold = holds.lockById(id).filter(r -> r.userId().equals(userId))
                .orElseThrow(ReservationNotFound::new);
        if (hold.status() == Reservation.Status.ACTIVE && !databaseNow().isBefore(hold.expiresAt())) {
            return Reservation.Status.EXPIRED;
        }
        return hold.status();
    }

    /** Internal checkout commands. The caller supplies the authenticated owner. */
    public Reservation.Status confirm(UUID id, String userId) {
        return settle(id, userId, Reservation.Command.CONFIRM);
    }

    public Reservation.Status release(UUID id, String userId) {
        return settle(id, userId, Reservation.Command.RELEASE);
    }

    /** Internal expiry worker entry point. Never expose this as a customer command. */
    public Reservation.Status expireIfDue(UUID id) {
        return settle(id, null, Reservation.Command.EXPIRE_IF_DUE);
    }

    private Reservation.Status settle(UUID id, String userId, Reservation.Command command) {
        if (id == null) throw new IllegalArgumentException("Reservation ID is required");
        Reservation hold = holds.lockById(id).orElseThrow(ReservationNotFound::new);
        if (command != Reservation.Command.EXPIRE_IF_DUE && !hold.userId().equals(userId)) {
            throw new ReservationNotFound();
        }
        if (hold.status() != Reservation.Status.ACTIVE) return hold.status();

        // Always lock in the same order: reservation, then its stock row.
        // Resolve the composite key without first reading an unlocked stock snapshot.
        Object stockId = entityManager.getEntityManagerFactory().getPersistenceUnitUtil()
                .getIdentifier(hold.inventory());
        Inventory stock = entityManager.find(Inventory.class, stockId, LockModeType.PESSIMISTIC_WRITE);
        if (stock == null) throw new IllegalStateException("Missing reservation stock");
        Instant now = databaseNow();
        if (hold.apply(command, now)) {
            // Hibernate assigns the new @Version at flush. Snapshot that value.
            entityManager.flush();
            entityManager.persist(InventoryOutbox.settled(hold, now));
        }
        return hold.status();
    }

    private Instant databaseNow() {
        // PostgreSQL now() would report transaction start, possibly before a lock wait.
        return (Instant) entityManager.createNativeQuery("select clock_timestamp()", Instant.class)
                .getSingleResult();
    }

    public static class ReservationNotFound extends RuntimeException {
        public ReservationNotFound() { super("Reservation not found"); }
    }

    public static class IdempotencyConflict extends RuntimeException {
        public IdempotencyConflict() { super("Key already used for a different reservation request"); }
    }

    public static class StockUnavailable extends RuntimeException {
        public StockUnavailable() { super("No matching stock for this quantity"); }
    }
}
