package com.blinkut.inventory.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import java.io.Serializable;

@Embeddable
public record InventoryId(
        @Column(name = "store_id", length = 64) String storeId,
        @Column(name = "product_id", length = 64) String productId
) implements Serializable {
    public InventoryId {
        if (storeId == null || storeId.isBlank() || productId == null || productId.isBlank()) {
            throw new IllegalArgumentException("Store and product are required");
        }
    }
}
