package com.blinkut.inventory.entity;

import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Version;

@Entity
public class Inventory {
    @EmbeddedId
    private InventoryId id;
    private int total;
    private int available;
    private int reserved;
    private int sold;
    @Version
    private long version;

    protected Inventory() {}

    public Inventory(InventoryId id, int initialStock) {
        if (initialStock < 0) throw new IllegalArgumentException("Stock cannot be negative");
        this.id = id;
        total = initialStock;
        available = initialStock;
    }

    // Only a locked, active reservation may consume its own reserved quantity.
    void settleReserved(int qty, Reservation.Status outcome) {
        if (qty <= 0 || reserved < qty) {
            throw new IllegalStateException("Reservation exceeds held stock");
        }
        switch (outcome) {
            case CONFIRMED -> sold += qty;
            case RELEASED, EXPIRED -> available += qty;
            case ACTIVE -> throw new IllegalArgumentException("Expected a terminal outcome");
        }
        reserved -= qty;
    }

    public InventoryId id() { return id; }
    public int total() { return total; }
    public int available() { return available; }
    public int reserved() { return reserved; }
    public int sold() { return sold; }
    public long version() { return version; }
}
