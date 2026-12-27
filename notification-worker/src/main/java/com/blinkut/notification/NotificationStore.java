package com.blinkut.notification;

import jakarta.persistence.EntityManager;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.hibernate.Session;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Service
@Transactional(isolation = Isolation.READ_COMMITTED, timeout = 10)
public class NotificationStore {
    public enum Result { DELIVERED, DUPLICATE, INVALID_EVENT, IDENTITY_CONFLICT, ALREADY_REPLAYED }

    private final EntityManager db;
    private final ObjectMapper json;

    public NotificationStore(EntityManager db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    public Result accept(ConsumerRecord<byte[], byte[]> record) {
        OrderEvent event;
        try {
            event = OrderEvent.parse(json, record.key(), record.value());
        } catch (JacksonException | IllegalArgumentException | DateTimeException invalid) {
            return quarantine(record, Result.INVALID_EVENT);
        }
        // Never classify a database/network failure as a bad message.
        var result = deliver(event);
        return result == Result.IDENTITY_CONFLICT ? quarantine(record, result) : result;
    }

    private Result deliver(OrderEvent event) {
        int inserted = db.createNativeQuery("""
                insert into {h-schema}notification
                    (event_id, order_id, order_sequence, buyer_id, event_type, message, occurred_at)
                values (:event, :order, :sequence, :buyer, :type, :message, :time)
                on conflict do nothing
                """).setParameter("event", event.id()).setParameter("order", event.orderId())
                .setParameter("sequence", event.sequence()).setParameter("buyer", event.buyer())
                .setParameter("type", event.type().name()).setParameter("message", event.type().message)
                .setParameter("time", event.occurredAt()).executeUpdate();
        if (inserted == 1) return Result.DELIVERED;
        // A repeated ID must describe the same notification. A conflicting buyer is never overwritten.
        var existing = db.createQuery("from Notification where eventId = :id", Notification.class)
                .setParameter("id", event.id()).getSingleResultOrNull();
        return existing != null && existing.matches(event) ? Result.DUPLICATE : Result.IDENTITY_CONFLICT;
    }

    private Result quarantine(ConsumerRecord<byte[], byte[]> record, Result reason) {
        db.createNativeQuery("""
                insert into {h-schema}notification_dead_letter
                    (topic, partition_id, offset_id, original_key, original_value, reason)
                values (:topic, :p, :off, :key, :value, :reason)
                on conflict (topic, partition_id, offset_id) do nothing
                """).setParameter("topic", record.topic()).setParameter("p", record.partition())
                .setParameter("off", record.offset()).setParameter("key", record.key())
                .setParameter("value", record.value()).setParameter("reason", reason.name()).executeUpdate();
        return reason;
    }

    public record Letter(byte[] originalKey, byte[] originalValue, UUID replayEventId) {}

    public Result replay(long id, byte[] corrected) {
        var letter = db.unwrap(Session.class).createNativeQuery("""
                select original_key, original_value, replay_event_id
                  from {h-schema}notification_dead_letter where id = :id for update
                """, Letter.class).setParameter("id", id).getSingleResultOrNull();
        if (letter == null) throw new IllegalArgumentException("Unknown dead letter");
        if (letter.replayEventId() != null) return Result.ALREADY_REPLAYED;
        byte[] key = letter.originalKey();
        byte[] value = letter.originalValue();
        if (corrected != null) {
            value = corrected;
            String order = json.readTree(value).path("order_id").stringValue();
            if (order == null) throw new IllegalArgumentException("Missing corrected order ID");
            key = order.getBytes(StandardCharsets.UTF_8);
        }
        var event = OrderEvent.parse(json, key, value);
        var result = deliver(event);
        if (result == Result.IDENTITY_CONFLICT) throw new IllegalStateException("Conflicting event identity");
        db.createNativeQuery("""
                update {h-schema}notification_dead_letter set replayed_at = clock_timestamp(), replay_event_id = :event
                 where id = :id
                """).setParameter("id", id).setParameter("event", event.id()).executeUpdate();
        return result;
    }

    @Transactional(readOnly = true)
    public List<Notification.View> list(String buyer, long before, int size) {
        return db.createQuery("""
                from Notification where buyerId = :buyer and id < :before order by id desc
                """, Notification.class).setParameter("buyer", buyer).setParameter("before", before)
                .setMaxResults(size).getResultList().stream().map(Notification::view).toList();
    }
}
