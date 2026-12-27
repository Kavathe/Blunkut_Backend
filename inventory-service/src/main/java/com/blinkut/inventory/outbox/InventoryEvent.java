package com.blinkut.inventory.outbox;

import com.blinkut.inventory.entity.InventoryOutbox;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

/** Wire contract. Only the snapshot captured at the original inventory commit is used. */
public record InventoryEvent(
        @JsonProperty("schema_version") int schemaVersion,
        @JsonProperty("event_id") UUID eventId,
        @JsonProperty("event_type") String eventType,
        @JsonProperty("store_id") String storeId,
        @JsonProperty("product_id") String productId,
        @JsonProperty("inventory_version") long inventoryVersion,
        @JsonProperty("reservation_id") UUID reservationId,
        int qty,
        int available,
        @JsonProperty("occurred_at") String occurredAt,
        @com.fasterxml.jackson.annotation.JsonIgnore String correlationId) {

    static InventoryEvent from(InventoryOutbox row, UUID holdId) {
        return new InventoryEvent(1, row.eventId(), row.eventType(), row.inventoryId().storeId(),
                row.inventoryId().productId(), row.inventoryVersion(), holdId,
                row.qty(), row.available(), row.occurredAt().toString(), row.correlationId());
    }

    // A dot cannot occur in either Base64URL component, even for unusual store/product IDs.
    public String key() {
        var base64 = Base64.getUrlEncoder().withoutPadding();
        return base64.encodeToString(storeId.getBytes(StandardCharsets.UTF_8)) + "."
                + base64.encodeToString(productId.getBytes(StandardCharsets.UTF_8));
    }
}
