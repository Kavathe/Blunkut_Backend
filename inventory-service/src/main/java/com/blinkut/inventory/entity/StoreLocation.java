package com.blinkut.inventory.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embedded;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "store_location")
public class StoreLocation {
    @Id
    @Column(name = "store_id", length = 64)
    private String storeId;

    @Embedded
    private GeoPoint location;

    protected StoreLocation() {}

    public String storeId() { return storeId; }
    public GeoPoint location() { return location; }
}
