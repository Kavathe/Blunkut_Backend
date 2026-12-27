package com.blinkut.catalog.projection;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** Availability comes from snapshots. Sales history uses confirmation quantities and event time. */
record InventorySnapshot(@JsonProperty("event_id") UUID eventId,
                         @JsonProperty("store_id") String storeId,
                         @JsonProperty("product_id") String productId,
                         @JsonProperty("inventory_version") long version,
                         int available,
                         @JsonProperty("event_type") String eventType,
                         @JsonProperty("reservation_id") UUID reservationId,
                         int qty,
                         @JsonProperty("occurred_at") String occurredAt) {
    private static final Set<String> TYPES = Set.of("InventorySeeded", "InventoryReserved",
            "InventoryConfirmed", "InventoryReleased", "InventoryExpired");

    static InventorySnapshot parse(JsonNode n, String key) {
        check(n != null && n.isObject() && n.size() == 10);
        check(number(n, "schema_version") == 1);
        String type = text(n, "event_type");
        check(TYPES.contains(type));
        String store = text(n, "store_id");
        String product = text(n, "product_id");
        check(store.length() <= 64 && product.length() <= 64);
        check((encode(store) + "." + encode(product)).equals(key));
        Instant occurredAt = Instant.parse(text(n, "occurred_at"));
        // Keep even malformed timestamps outside PostgreSQL's range out of the batch.
        int year = occurredAt.atOffset(java.time.ZoneOffset.UTC).getYear();
        check(year >= 1 && year <= 9999);
        UUID reservation = null;
        int available = Math.toIntExact(number(n, "available"));
        int qty = Math.toIntExact(number(n, "qty"));
        if (type.equals("InventorySeeded")) {
            check(n.path("reservation_id").isNull() && qty == available);
        } else {
            check(qty > 0);
            reservation = uuid(n, "reservation_id");
        }
        return new InventorySnapshot(uuid(n, "event_id"), store, product, number(n, "inventory_version"),
                available, type, reservation, qty, occurredAt.toString());
    }

    private static UUID uuid(JsonNode n, String name) {
        String raw = text(n, name);
        UUID value = UUID.fromString(raw);
        check(value.toString().equalsIgnoreCase(raw));
        return value;
    }

    private static String encode(String id) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(id.getBytes(StandardCharsets.UTF_8));
    }

    private static String text(JsonNode n, String name) {
        String value = n.path(name).stringValue();
        check(value != null && !value.isBlank() && value.indexOf(0) < 0);
        return value;
    }

    private static long number(JsonNode n, String name) {
        JsonNode value = n.path(name);
        check(value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0);
        return value.longValue();
    }

    private static void check(boolean condition) {
        if (!condition) throw new IllegalArgumentException("Invalid inventory v1 snapshot");
    }
}
