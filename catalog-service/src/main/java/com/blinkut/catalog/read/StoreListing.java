package com.blinkut.catalog.read;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

public record StoreListing(@JsonProperty("store_id") String storeId, List<Product> products) {
    public record Product(@JsonProperty("product_id") String productId, int available,
                          @JsonProperty("inventory_version") long inventoryVersion) {}

    static StoreListing from(String store, List<CatalogProduct> rows) {
        return new StoreListing(store, rows.stream()
                .map(p -> new Product(p.id().productId(), p.available(), p.inventoryVersion())).toList());
    }
}
