package com.blinkut.checkout;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

/** The stable v1 wire payload, captured before the order transaction commits. */
public record OrderEvent(
        @JsonProperty("schema_version") int schemaVersion,
        @JsonProperty("event_id") UUID eventId,
        @JsonProperty("event_type") String eventType,
        @JsonProperty("order_id") UUID orderId,
        @JsonProperty("order_sequence") int orderSequence,
        @JsonProperty("buyer_id") String buyerId,
        @JsonProperty("occurred_at") String occurredAt) {}
