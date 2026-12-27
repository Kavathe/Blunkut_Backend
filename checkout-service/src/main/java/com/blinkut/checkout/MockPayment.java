package com.blinkut.checkout;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "mock_payment")
public class MockPayment {
    @Id private UUID orderId;
    private UUID eventId;
    @Enumerated(EnumType.STRING) private PaymentEvent.Outcome outcome;
    private Instant nextDeliveryAt;
    private Instant refundedAt;

    protected MockPayment() {}

    MockPayment(UUID orderId, PaymentEvent.Outcome outcome, Instant nextDeliveryAt) {
        this.orderId = orderId;
        this.eventId = UUID.randomUUID();
        this.outcome = outcome;
        this.nextDeliveryAt = nextDeliveryAt;
    }

    PaymentEvent claim(Instant now) {
        nextDeliveryAt = now.plusSeconds(5);
        return new PaymentEvent(eventId, orderId, outcome);
    }

    void acknowledge() {
        nextDeliveryAt = null;
    }

    void refund(Instant now) {
        if (refundedAt == null) refundedAt = now;
    }
}
