package com.blinkut.inventory.outbox;

import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "inventory.outbox.enabled", havingValue = "true")
public class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);
    private final OutboxStore store;
    private final KafkaInventorySink sink;
    private final int batchSize;
    private final int leaseSeconds;

    public OutboxPublisher(OutboxStore store, KafkaInventorySink sink,
                           @Value("${inventory.outbox.batch-size}") int batchSize,
                           @Value("${inventory.outbox.lease-seconds}") int leaseSeconds) {
        if (batchSize < 1 || batchSize > 1000 || leaseSeconds < 30) {
            throw new IllegalArgumentException("Expected outbox batch size 1..1000 and lease >= 30 seconds");
        }
        this.store = store;
        this.sink = sink;
        this.batchSize = batchSize;
        this.leaseSeconds = leaseSeconds;
    }

    @Scheduled(fixedDelayString = "${inventory.outbox.delay-ms}",
               initialDelayString = "${inventory.outbox.initial-delay-ms}")
    public void poll() {
        // Drain a burst, but yield on empty, failure or shutdown.
        for (int i = 0; i < 20 && !Thread.currentThread().isInterrupted(); i++) {
            if (publishNext() == 0) break;
        }
    }

    public int publishNext() {
        UUID owner = UUID.randomUUID();
        var events = store.claim(owner, batchSize, leaseSeconds);
        if (events.isEmpty()) return 0;
        InventoryEvent first = events.getFirst();
        try {
            // The claim committed. No database connection is held while Kafka is unavailable.
            sink.send(events);
        } catch (RuntimeException failure) {
            int deferred = store.retry(owner);
            log.warn("Kafka delivery deferred event_id={} key={} rows={} cause={}",
                    first.eventId(), first.key(), deferred, failure.toString());
            return 0;
        }
        // A crash here can replay the same event IDs after the lease expires.
        int marked = store.published(owner);
        if (marked != events.size()) {
            log.warn("Outbox claim changed after Kafka commit event_id={} expected={} marked={}",
                    first.eventId(), events.size(), marked);
            return 0;
        }
        log.debug("Published inventory batch event_id={} key={} rows={}", first.eventId(), first.key(), marked);
        return marked;
    }
}
