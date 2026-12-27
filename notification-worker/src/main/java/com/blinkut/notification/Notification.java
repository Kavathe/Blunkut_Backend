package com.blinkut.notification;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import java.time.Instant;
import java.util.UUID;

@Entity
public class Notification {
    @Id private long id;
    private UUID eventId;
    private UUID orderId;
    private int orderSequence;
    private String buyerId;
    private String eventType;
    private String message;
    private Instant occurredAt;
    private Instant deliveredAt;

    protected Notification() {}

    boolean matches(OrderEvent event) {
        return eventId.equals(event.id()) && orderId.equals(event.orderId()) && orderSequence == event.sequence()
                && eventType.equals(event.type().name()) && buyerId.equals(event.buyer())
                && occurredAt.equals(event.occurredAt());
    }

    public record View(long id, UUID order_id, String event_type, String message,
                       Instant occurred_at, Instant delivered_at) {}

    View view() {
        return new View(id, orderId, eventType, message, occurredAt, deliveredAt);
    }
}
