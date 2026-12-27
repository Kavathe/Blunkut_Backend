package com.blinkut.catalog.read;

import jakarta.persistence.*;
import java.io.Serializable;

@Entity
@Table(name = "catalog_product")
public class CatalogProduct {
    @Embeddable
    public record Key(@Column(name = "store_id", length = 64) String storeId,
                      @Column(name = "product_id", length = 64) String productId) implements Serializable {}

    @EmbeddedId private Key id;
    @Column(nullable = false) private int available;
    @Column(name = "inventory_version", nullable = false) private long inventoryVersion;

    protected CatalogProduct() {}

    public Key id() { return id; }
    public int available() { return available; }
    public long inventoryVersion() { return inventoryVersion; }
}
