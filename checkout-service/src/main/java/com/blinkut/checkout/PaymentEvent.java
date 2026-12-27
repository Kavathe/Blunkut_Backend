package com.blinkut.checkout;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

public record PaymentEvent(@JsonProperty("event_id") UUID eventId,
                           @JsonProperty("order_id") UUID orderId,
                           Outcome status) {
    public enum Outcome { SUCCESS, FAILED }

    public PaymentEvent {
        if (eventId == null || orderId == null || status == null) {
            throw new IllegalArgumentException("Payment event is incomplete");
        }
    }
}
