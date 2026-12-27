package com.blinkut.checkout;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "checkout_order")
public class CheckoutOrder {
    public enum Status {
        PENDING_PAYMENT, CONFIRMING, CONFIRMED, RELEASING, RELEASING_PAID,
        CANCELLED, REFUND_PENDING, REFUNDED, REVIEW_REQUIRED
    }

    @Id private UUID id;
    @Column(updatable = false) private String buyer;
    @Column(updatable = false, length = 64) private String correlationId;
    @Column(updatable = false) private UUID reservationId;
    @Column(updatable = false) private Instant paymentDeadline;
    @Enumerated(EnumType.STRING) private Status status;
    private Instant nextAttemptAt;

    protected CheckoutOrder() {}

    String correlationId() { return correlationId == null ? id.toString() : correlationId; }
    public UUID id() { return id; }
    public String buyer() { return buyer; }
    public UUID reservationId() { return reservationId; }
    public Status status() { return status; }

    // Only the transaction holding the order row lock may advance this state machine.
    void payment(PaymentEvent.Outcome outcome, Instant now) {
        if (outcome == PaymentEvent.Outcome.FAILED) {
            if (status == Status.PENDING_PAYMENT) move(Status.RELEASING, now);
            return;
        }
        switch (status) {
            case PENDING_PAYMENT -> move(now.isBefore(paymentDeadline)
                    ? Status.CONFIRMING : Status.RELEASING_PAID, now);
            case RELEASING -> move(Status.RELEASING_PAID, now);
            case CANCELLED -> move(Status.REFUND_PENDING, now);
            default -> { /* Success was already handled or requires manual review. */ }
        }
    }

    void claim(Instant now) {
        if (status == Status.PENDING_PAYMENT) {
            if (now.isBefore(paymentDeadline)) throw new IllegalStateException("Payment is still pending");
            status = Status.RELEASING;
        }
        // A crash or lost reply leaves this command eligible again after the lease.
        nextAttemptAt = now.plusSeconds(5);
    }

    void settled(InventoryClient.State result, Instant now) {
        if (result == InventoryClient.State.ACTIVE) return;
        switch (status) {
            case CONFIRMING -> {
                if (result == InventoryClient.State.CONFIRMED) move(Status.CONFIRMED, null);
                else move(Status.REFUND_PENDING, now);
            }
            case RELEASING, RELEASING_PAID -> {
                if (result == InventoryClient.State.CONFIRMED) move(Status.REVIEW_REQUIRED, null);
                else if (status == Status.RELEASING_PAID) move(Status.REFUND_PENDING, now);
                else move(Status.CANCELLED, null);
            }
            default -> { /* A different worker already completed this command. */ }
        }
    }

    void refunded() {
        if (status != Status.REFUND_PENDING) throw new IllegalStateException("Refund not due");
        move(Status.REFUNDED, null);
    }

    private void move(Status target, Instant next) {
        status = target;
        nextAttemptAt = next;
    }
}
