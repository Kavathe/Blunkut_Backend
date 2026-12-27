package com.blinkut.notification;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Consumer-side validation of the versioned Checkout contract. */
record OrderEvent(UUID id, UUID orderId, int sequence, String buyer, Type type, Instant occurredAt) {
    enum Type {
        OrderConfirmed("Your order is confirmed."),
        OrderCancelled("Your order was cancelled. The reserved stock has been released."),
        OrderRefunded("Your payment was refunded because the order could not be completed.");

        final String message;
        Type(String message) { this.message = message; }
    }

    static OrderEvent parse(ObjectMapper json, byte[] key, byte[] value) {
        check(value != null && value.length > 0);
        JsonNode node = json.readTree(value);
        check(node != null && node.isObject() && node.size() == 7 && positive(node, "schema_version") == 1);
        UUID order = uuid(node, "order_id");
        check(Arrays.equals(key, order.toString().getBytes(StandardCharsets.UTF_8)));
        String buyer = text(node, "buyer_id");
        check(buyer.length() <= 128 && StandardCharsets.UTF_8.newEncoder().canEncode(buyer));
        String time = text(node, "occurred_at");
        check(time.length() >= 20 && time.length() <= 27 && time.charAt(4) == '-' && time.endsWith("Z"));
        Instant at = Instant.parse(time);
        check(at.getNano() % 1000 == 0 && at.isAfter(Instant.EPOCH));
        return new OrderEvent(uuid(node, "event_id"), order, positive(node, "order_sequence"),
                buyer, Type.valueOf(text(node, "event_type")), at);
    }

    private static int positive(JsonNode node, String name) {
        JsonNode number = node.path(name);
        check(number.isIntegralNumber() && number.canConvertToInt() && number.intValue() > 0);
        return number.intValue();
    }

    private static UUID uuid(JsonNode node, String name) {
        String raw = text(node, name);
        UUID result = UUID.fromString(raw);
        check(result.toString().equals(raw));
        return result;
    }

    private static String text(JsonNode node, String name) {
        String text = node.path(name).stringValue();
        check(text != null && !text.isBlank() && text.indexOf(0) < 0);
        return text;
    }

    private static void check(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid order event");
    }
}
