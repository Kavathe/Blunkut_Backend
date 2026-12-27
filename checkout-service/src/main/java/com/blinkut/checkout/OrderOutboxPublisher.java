package com.blinkut.checkout;

import java.util.UUID;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.producer.ProducerRecord;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "checkout.outbox.enabled", havingValue = "true")
public class OrderOutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OrderOutboxPublisher.class);
    private final OrderOutboxStore store;
    private final KafkaTemplate<String, String> kafka;
    private final String topic;

    public OrderOutboxPublisher(OrderOutboxStore store, KafkaTemplate<String, String> kafka,
                                @Value("${checkout.outbox.topic}") String topic) {
        this.store = store;
        this.kafka = kafka;
        this.topic = topic;
    }

    @Scheduled(fixedDelayString = "${checkout.outbox.delay-ms}",
            initialDelayString = "${checkout.outbox.initial-delay-ms}")
    public void poll() {
        for (int i = 0; i < 20 && !Thread.currentThread().isInterrupted(); i++) {
            if (publishNext() == 0) break;
        }
    }

    public int publishNext() {
        UUID owner = UUID.randomUUID();
        var rows = store.claim(owner);
        if (rows.isEmpty()) return 0;
        try {
            // No database transaction while sending. Each order has at most one head in this batch.
            var sends = rows.stream()
                    .map(row -> {
                        var record = new ProducerRecord<>(topic, row.orderId().toString(), row.payload());
                        record.headers().add(RequestTelemetry.HEADER, row.correlationId().getBytes(StandardCharsets.US_ASCII));
                        return kafka.send(record);
                    })
                    .toArray(CompletableFuture<?>[]::new);
            CompletableFuture.allOf(sends).join();
        } catch (RuntimeException failure) {
            // Some sends might have succeeded. Redelivery uses the original event IDs.
            store.defer(owner);
            log.warn("order_publish_retry event_id={} order_id={} count={} error={}",
                    rows.getFirst().eventId(), rows.getFirst().orderId(), rows.size(), failure.getClass().getSimpleName());
            return 0;
        }
        int marked = store.published(owner);
        if (marked != rows.size()) {
            log.warn("order_publish_lease_changed claim_id={} marked={} expected={}", owner, marked, rows.size());
        }
        return marked;
    }
}
