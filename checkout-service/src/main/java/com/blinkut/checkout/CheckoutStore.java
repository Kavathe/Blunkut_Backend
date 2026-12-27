package com.blinkut.checkout;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.hibernate.Session;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** Each public call is one short PostgreSQL transaction. No HTTP client belongs here. */
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class CheckoutStore {
    static final int BATCH_SIZE = 16;

    public record Work(UUID id, UUID reservation, String buyer, CheckoutOrder.Status action, String correlationId) {}
    public record Callback(PaymentEvent event, String correlationId) {}

    private final EntityManager db;
    private final OrderOutboxStore outbox;
    private final Duration timeout;
    private final Duration delay;
    private final int failurePercent;
    private final boolean callbacks;

    public CheckoutStore(EntityManager db, OrderOutboxStore outbox,
                         @Value("${checkout.payment-timeout}") Duration timeout,
                         @Value("${checkout.mock-delay}") Duration delay,
                         @Value("${checkout.mock-failure-percent}") int failurePercent,
                         @Value("${checkout.mock-callbacks}") boolean callbacks) {
        if (timeout.toMillis() < 1 || delay.isNegative() || failurePercent < 0 || failurePercent > 100) {
            throw new IllegalArgumentException("Invalid payment timing or failure percentage");
        }
        this.db = db;
        this.outbox = outbox;
        this.timeout = timeout;
        this.delay = delay;
        this.failurePercent = failurePercent;
        this.callbacks = callbacks;
    }

    public Optional<CheckoutOrder> replay(String buyer, String key, UUID reservation) {
        var order = db.unwrap(Session.class).createNativeQuery("""
                select * from {h-schema}checkout_order where buyer = :buyer and request_key = :key
                """, CheckoutOrder.class).setParameter("buyer", buyer).setParameter("key", key)
                .getSingleResultOrNull();
        if (order != null && !reservation.equals(order.reservationId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Key already used for another reservation");
        }
        return Optional.ofNullable(order);
    }

    public CheckoutOrder start(String buyer, String key, UUID reservation) {
        UUID id = UUID.randomUUID();
        Instant now = now();
        int inserted = db.createNativeQuery("""
                insert into {h-schema}checkout_order
                    (id, buyer, request_key, reservation_id, status, payment_deadline, next_attempt_at, correlation_id)
                values (:id, :buyer, :key, :reservation, 'PENDING_PAYMENT', :deadline, :deadline, :correlation)
                on conflict do nothing
                """).setParameter("id", id).setParameter("buyer", buyer).setParameter("key", key)
                .setParameter("correlation", RequestTelemetry.currentId())
                .setParameter("reservation", reservation).setParameter("deadline", now.plus(timeout))
                .executeUpdate();
        if (inserted == 0) {
            // A concurrent checkout may have committed while the INSERT waited.
            return replay(buyer, key, reservation).orElseThrow(() ->
                    new ResponseStatusException(HttpStatus.CONFLICT, "Reservation already has an order"));
        }
        var outcome = ThreadLocalRandom.current().nextInt(100) < failurePercent
                ? PaymentEvent.Outcome.FAILED : PaymentEvent.Outcome.SUCCESS;
        db.persist(new MockPayment(id, outcome, callbacks ? now.plus(delay) : null));
        return db.find(CheckoutOrder.class, id);
    }

    public CheckoutOrder read(UUID id, String buyer) {
        var order = db.find(CheckoutOrder.class, id);
        if (order == null || !order.buyer().equals(buyer)) throw missing();
        return order;
    }

    public void accept(PaymentEvent event) {
        var order = lock(event.orderId());
        int inserted = db.createNativeQuery("""
                insert into {h-schema}payment_event (event_id, order_id, outcome)
                values (:event, :id, :outcome) on conflict do nothing
                """).setParameter("event", event.eventId()).setParameter("id", event.orderId())
                .setParameter("outcome", event.status().name()).executeUpdate();
        if (inserted == 0) {
            if (db.createNativeQuery("""
                    select 1 from {h-schema}payment_event
                    where event_id = :event and order_id = :id and outcome = :outcome
                    """).setParameter("event", event.eventId()).setParameter("id", event.orderId())
                    .setParameter("outcome", event.status().name()).getResultList().isEmpty()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Payment event ID reused");
            }
            return;
        }
        order.payment(event.status(), now());
        // Receipt, state change and callback acknowledgement commit together.
        payment(order.id()).acknowledge();
    }

    public List<Callback> claimCallbacks() {
        List<MockPayment> due = db.unwrap(Session.class).createNativeQuery("""
                select * from {h-schema}mock_payment where next_delivery_at <= statement_timestamp()
                order by next_delivery_at, order_id for update skip locked
                """, MockPayment.class).setMaxResults(BATCH_SIZE).getResultList();
        if (due.isEmpty()) return List.of();
        Instant now = now();
        var events = due.stream().map(payment -> payment.claim(now)).toList();
        // Read all immutable IDs in one query. No additional order locks or network calls here.
        var orders = db.createQuery("select o from CheckoutOrder o where o.id in :ids", CheckoutOrder.class)
                .setParameter("ids", events.stream().map(PaymentEvent::orderId).toList()).getResultList();
        var ids = new java.util.HashMap<UUID, String>();
        orders.forEach(order -> ids.put(order.id(), order.correlationId()));
        return events.stream().map(event -> new Callback(event, ids.get(event.orderId()))).toList();
    }

    public List<Work> claimWork() {
        List<CheckoutOrder> due = db.unwrap(Session.class).createNativeQuery("""
                select * from {h-schema}checkout_order where next_attempt_at <= statement_timestamp()
                order by next_attempt_at, id for update skip locked
                """, CheckoutOrder.class).setMaxResults(BATCH_SIZE).getResultList();
        if (due.isEmpty()) return List.of();
        Instant now = now();
        return due.stream().map(order -> {
            order.claim(now);
            return new Work(order.id(), order.reservationId(), order.buyer(), order.status(), order.correlationId());
        }).toList();
    }

    public void settle(Work work, InventoryClient.State result) {
        var order = lock(work.id());
        // A late payment can change RELEASING to RELEASING_PAID in flight.
        // The next lease will repeat the same idempotent release in that case.
        if (order.status() != work.action()) return;
        Instant now = now();
        order.settled(result, now);
        if (order.status() == CheckoutOrder.Status.CONFIRMED || order.status() == CheckoutOrder.Status.CANCELLED) {
            outbox.append(order, now);
        }
    }

    public void refund(UUID id) {
        var order = lock(id);
        if (order.status() == CheckoutOrder.Status.REFUND_PENDING) {
            Instant now = now();
            payment(id).refund(now);
            order.refunded();
            outbox.append(order, now);
        }
    }

    private CheckoutOrder lock(UUID id) {
        var order = db.find(CheckoutOrder.class, id, LockModeType.PESSIMISTIC_WRITE);
        if (order == null) throw missing();
        return order;
    }

    private MockPayment payment(UUID id) {
        return db.find(MockPayment.class, id, LockModeType.PESSIMISTIC_WRITE);
    }

    private Instant now() {
        return db.unwrap(Session.class).createNativeQuery("select clock_timestamp()", Instant.class).getSingleResult();
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found");
    }
}
