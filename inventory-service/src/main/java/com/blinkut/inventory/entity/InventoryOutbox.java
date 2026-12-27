package com.blinkut.inventory.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "inventory_outbox")
public class InventoryOutbox {
    @Id
    @Column(name = "event_id")
    private UUID eventId;

    @Column(name = "event_type", length = 48, nullable = false, updatable = false)
    private String eventType;

    // Only InventorySeeded has no associated hold. V4 enforces this in PostgreSQL.
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "reservation_id", updatable = false)
    private Reservation reservation;

    // Snapshot fields allow publishing without reading live stock again.
    @Embedded
    private InventoryId inventoryId;

    @Column(name = "inventory_version", nullable = false, updatable = false)
    private long inventoryVersion;

    @Column(nullable = false, updatable = false)
    private int qty;

    @Column(nullable = false, updatable = false)
    private int available;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    @Column(name = "correlation_id", length = 64, updatable = false)
    private String correlationId;

    @Column(name = "published_at")
    private Instant publishedAt;

    protected InventoryOutbox() {}

    public static InventoryOutbox reserved(Reservation hold, Instant now) {
        if (hold.status() != Reservation.Status.ACTIVE) {
            throw new IllegalArgumentException("InventoryReserved requires an active reservation");
        }
        return snapshot(hold, "InventoryReserved", now);
    }

    public static InventoryOutbox settled(Reservation hold, Instant now) {
        String type = switch (hold.status()) {
            case CONFIRMED -> "InventoryConfirmed";
            case RELEASED -> "InventoryReleased";
            case EXPIRED -> "InventoryExpired";
            case ACTIVE -> throw new IllegalArgumentException("Active hold has no terminal event");
        };
        return snapshot(hold, type, now);
    }

    private static InventoryOutbox snapshot(Reservation hold, String type, Instant now) {
        Inventory stock = hold.inventory();
        InventoryOutbox event = new InventoryOutbox();
        event.eventId = UUID.randomUUID();
        event.eventType = type;
        event.correlationId = com.blinkut.inventory.RequestTelemetry.currentId();
        event.reservation = hold;
        event.inventoryId = stock.id();
        event.inventoryVersion = stock.version();
        event.qty = hold.qty();
        event.available = stock.available();
        event.occurredAt = Objects.requireNonNull(now, "occurredAt");
        return event;
    }

    public String correlationId() { return correlationId == null ? eventId.toString() : correlationId; }
    public UUID eventId() { return eventId; }
    public String eventType() { return eventType; }
    public Reservation reservation() { return reservation; }
    public InventoryId inventoryId() { return inventoryId; }
    public long inventoryVersion() { return inventoryVersion; }
    public int qty() { return qty; }
    public int available() { return available; }
    public Instant occurredAt() { return occurredAt; }
    public Instant publishedAt() { return publishedAt; }
}
