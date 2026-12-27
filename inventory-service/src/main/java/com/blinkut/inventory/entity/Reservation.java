package com.blinkut.inventory.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "reservation")
public class Reservation {
    public enum Status { ACTIVE, CONFIRMED, RELEASED, EXPIRED }

    public enum Command { CONFIRM, RELEASE, EXPIRE_IF_DUE }

    @Id
    private UUID id;

    // One stock row can have many independent holds. The pair is immutable.
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumns({
        @JoinColumn(name = "store_id", referencedColumnName = "store_id",
                    nullable = false, updatable = false),
        @JoinColumn(name = "product_id", referencedColumnName = "product_id",
                    nullable = false, updatable = false)
    })
    private Inventory inventory;

    @Column(name = "user_id", length = 128, nullable = false, updatable = false)
    private String userId;

    @Column(nullable = false, updatable = false)
    private int qty;

    @Enumerated(EnumType.STRING)
    @Column(length = 16, nullable = false)
    private Status status;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Version
    private long version;

    protected Reservation() {}

    public Reservation(Inventory inventory, String userId, int qty, Instant expiresAt) {
        this(UUID.randomUUID(), inventory, userId, qty, expiresAt);
    }

    public Reservation(UUID id, Inventory inventory, String userId, int qty, Instant expiresAt) {
        if (qty <= 0) throw new IllegalArgumentException("Quantity must be positive");
        if (userId == null || userId.isBlank() || userId.length() > 128) {
            throw new IllegalArgumentException("A valid buyer is required");
        }
        this.id = Objects.requireNonNull(id, "id");
        this.inventory = Objects.requireNonNull(inventory, "inventory");
        this.userId = userId;
        this.qty = qty;
        this.status = Status.ACTIVE;
        this.expiresAt = Objects.requireNonNull(expiresAt, "expiresAt");
    }

    /**
     * Called with both rows locked. True means this invocation changed the hold
     * and must create a single event. An expired hold can never become sold.
     */
    public boolean apply(Command command, Instant now) {
        Objects.requireNonNull(command, "command");
        Objects.requireNonNull(now, "now");
        if (status != Status.ACTIVE) return false;

        Status next;
        if (!now.isBefore(expiresAt)) {
            next = Status.EXPIRED;
        } else {
            if (command == Command.EXPIRE_IF_DUE) return false;
            next = command == Command.CONFIRM ? Status.CONFIRMED : Status.RELEASED;
        }
        inventory.settleReserved(qty, next);
        status = next;
        return true;
    }

    public UUID id() { return id; }
    public Inventory inventory() { return inventory; }
    public String userId() { return userId; }
    public int qty() { return qty; }
    public Status status() { return status; }
    public Instant expiresAt() { return expiresAt; }
    public long version() { return version; }
}
