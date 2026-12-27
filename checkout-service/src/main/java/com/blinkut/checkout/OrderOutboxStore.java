package com.blinkut.checkout;

import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.hibernate.Session;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Repository
public class OrderOutboxStore {
    public record Message(UUID eventId, UUID orderId, String payload, String correlationId) {}

    private final EntityManager db;
    private final ObjectMapper json;

    public OrderOutboxStore(EntityManager db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    // CheckoutStore already holds the order lock. The event and state must commit together.
    @Transactional(propagation = Propagation.MANDATORY)
    public void append(CheckoutOrder order, Instant now) {
        String type = switch (order.status()) {
            case CONFIRMED -> "OrderConfirmed";
            case CANCELLED -> "OrderCancelled";
            case REFUNDED -> "OrderRefunded";
            default -> throw new IllegalArgumentException("No notification for this order state");
        };
        int sequence = db.unwrap(Session.class).createNativeQuery("""
                select coalesce(max(order_sequence), 0) + 1 from {h-schema}order_outbox where order_id = :id
                """, Integer.class).setParameter("id", order.id()).getSingleResult();
        var event = new OrderEvent(1, UUID.randomUUID(), type, order.id(), sequence, order.buyer(), now.toString());
        db.createNativeQuery("""
                insert into {h-schema}order_outbox(event_id, order_id, order_sequence, event_type, payload, occurred_at)
                values (:event, :id, :seq, :type, :payload, :now)
                """).setParameter("event", event.eventId()).setParameter("id", order.id())
                .setParameter("seq", sequence).setParameter("type", type)
                .setParameter("payload", json.writeValueAsString(event)).setParameter("now", now).executeUpdate();
    }

    // Skip locked orders, but never bypass an earlier unpublished event on the same order.
    @Transactional(timeout = 5)
    public List<Message> claim(UUID owner) {
        return db.unwrap(Session.class).createNativeQuery("""
                with due as (
                    select e.event_id from {h-schema}order_outbox e
                    where e.published_at is null and e.ready_at <= statement_timestamp()
                      and not exists (
                        select 1 from {h-schema}order_outbox prior
                        where prior.order_id = e.order_id and prior.published_at is null
                          and prior.order_sequence < e.order_sequence
                      )
                    order by e.ready_at, e.event_id limit 200 for update of e skip locked
                ), leased as (
                    update {h-schema}order_outbox e
                    set claim_id = :owner, ready_at = clock_timestamp() + interval '60 seconds',
                        attempts = attempts + 1
                    from due where e.event_id = due.event_id
                    returning e.event_id, e.order_id, e.payload
                )
                select l.*, coalesce(o.correlation_id, cast(o.id as text)) as correlation_id
                from leased l join {h-schema}checkout_order o on l.order_id = o.id
                """, Message.class).setParameter("owner", owner).getResultList();
    }

    @Transactional(timeout = 5)
    public int published(UUID owner) {
        return db.createNativeQuery("""
                update {h-schema}order_outbox
                   set published_at = clock_timestamp(), ready_at = null, claim_id = null
                 where claim_id = :owner and published_at is null
                """).setParameter("owner", owner).executeUpdate();
    }

    @Transactional(timeout = 5)
    public void defer(UUID owner) {
        db.createNativeQuery("""
                update {h-schema}order_outbox set claim_id = null,
                    ready_at = clock_timestamp() + least(60, power(2, least(6, attempts - 1))) * interval '1 second'
                where claim_id = :owner and published_at is null
                """).setParameter("owner", owner).executeUpdate();
    }
}
