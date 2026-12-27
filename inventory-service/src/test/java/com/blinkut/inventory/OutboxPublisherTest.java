package com.blinkut.inventory;

import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.outbox.InventoryEvent;
import com.blinkut.inventory.outbox.KafkaInventorySink;
import com.blinkut.inventory.outbox.OutboxPublisher;
import com.blinkut.inventory.outbox.OutboxStore;
import com.blinkut.inventory.repository.InventoryRepository;
import com.blinkut.inventory.service.ReservationService;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "inventory.expiry.enabled=false", "inventory.outbox.enabled=true",
        "inventory.outbox.initial-delay-ms=3600000", "inventory.outbox.batch-size=2",
        "spring.flyway.schemas=inventory_outbox_test",
        "spring.flyway.default-schema=inventory_outbox_test",
        "spring.jpa.properties.hibernate.default_schema=inventory_outbox_test",
        "logging.level.kafka=WARN", "logging.level.org.apache.kafka=WARN"
})
@EmbeddedKafka(partitions = 3, topics = "blinkut.inventory.v1", brokerProperties = {
        "transaction.state.log.replication.factor=1", "transaction.state.log.min.isr=1",
        "transaction.state.log.num.partitions=1", "offsets.topic.replication.factor=1"
})
@DirtiesContext
class OutboxPublisherTest {
    private static final String TOPIC = "blinkut.inventory.v1";
    private final InventoryId id = new InventoryId("outbox-" + UUID.randomUUID(), "P001");
    @Autowired InventoryRepository inventory;
    @Autowired ReservationService reservations;
    @Autowired OutboxStore store;
    @Autowired OutboxPublisher publisher;
    @Autowired KafkaInventorySink sink;
    @Autowired EmbeddedKafkaBroker broker;
    @Autowired JdbcTemplate sql;
    @Autowired ObjectMapper json;

    @BeforeEach
    void seed() {
        // Only this class runs in this disposable schema. Leave no earlier test work pending.
        sql.update("delete from inventory_outbox_test.inventory_outbox");
        inventory.seedForEvaluation(id.storeId(), id.productId(), 5, UUID.randomUUID());
    }

    @Test
    void orderedSnapshotsAcrossBatchesAreReadableFromTheBeginning() {
        UUID sold;
        try (var ignored = org.slf4j.MDC.putCloseable(RequestTelemetry.ID, "reservation-42")) {
            sold = reservations.reserve(id, "buyer", 2);
        }
        reservations.confirm(sold, "buyer");
        UUID released = reservations.reserve(id, "buyer", 1);
        reservations.release(released, "buyer");
        UUID expired = reservations.reserve(id, "buyer", 1);
        sql.update("update inventory_outbox_test.reservation set expires_at = now() where id = ?", expired);
        reservations.expireIfDue(expired);

        assertEquals(2, publisher.publishNext());
        assertEquals(5, pending());
        publisher.poll();
        assertEquals(0, pending());
        assertEquals(0, publisher.publishNext());
        var events = readFromBeginning(7);
        assertEquals(List.of("InventorySeeded", "InventoryReserved", "InventoryConfirmed",
                "InventoryReserved", "InventoryReleased", "InventoryReserved", "InventoryExpired"),
                events.stream().map(InventoryEvent::eventType).toList());
        assertEquals(List.of(5, 3, 3, 2, 3, 2, 3), events.stream().map(InventoryEvent::available).toList());
        assertNull(events.getFirst().reservationId());
        assertEquals(sold, events.get(1).reservationId());
        assertEquals(expired, events.getLast().reservationId());
        assertEquals(7, events.stream().map(InventoryEvent::eventId).distinct().count());
        for (int i = 0; i < events.size(); i++) assertEquals(i, events.get(i).inventoryVersion());
        assertEquals(events, readFromBeginning(7));
    }

    @Test
    void onlyOneReplicaCanClaimTheFirstBatch() throws Exception {
        reservations.reserve(id, "a", 1);
        reservations.reserve(id, "b", 1);
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return store.claim(UUID.randomUUID(), 2, 60); });
            var second = pool.submit(() -> { gate.await(5, TimeUnit.SECONDS); return store.claim(UUID.randomUUID(), 2, 60); });
            var a = first.get(10, TimeUnit.SECONDS);
            var b = second.get(10, TimeUnit.SECONDS);
            assertTrue(a.isEmpty() ^ b.isEmpty());
            assertEquals(List.of(0L, 1L), (a.isEmpty() ? b : a).stream().map(InventoryEvent::inventoryVersion).toList());
        }
        assertTrue(store.claim(UUID.randomUUID(), 2, 60).isEmpty());
        assertEquals(3, pending());
    }

    @Test
    void failedHeadDelaysOnlyItsOwnProductAndReturnsWithTheSameId() {
        reservations.reserve(id, "buyer", 1);
        var failing = mock(KafkaInventorySink.class);
        doAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            throw new IllegalStateException("simulated send failure");
        }).when(failing).send(anyList());
        assertEquals(0, new OutboxPublisher(store, failing, 1, 60).publishNext());
        assertEquals(2, pending());
        UUID original = sql.queryForObject("""
                select event_id from inventory_outbox_test.inventory_outbox
                where attempts = 1 and claim_id is null and ready_at > now() and published_at is null
                """, UUID.class);
        postpone(id);
        inventory.seedForEvaluation(id.storeId(), "P002", 8, UUID.randomUUID());
        assertEquals(1, publisher.publishNext());
        assertEquals(0, publisher.publishNext());
        assertEquals(2, pending());
        makeDue();
        assertEquals(2, publisher.publishNext());
        assertEquals(original, readFromBeginning(2).getFirst().eventId());
    }

    @Test
    void crashAfterKafkaCommitReplaysStableIdsAndFencesStaleUpdates() {
        UUID old = UUID.randomUUID();
        var batch = store.claim(old, 2, 60);
        sink.send(batch); // Simulate death before marking the database row published.
        assertEquals(1, pending());
        makeDue();
        UUID replacement = UUID.randomUUID();
        var retried = store.claim(replacement, 2, 60);
        assertEquals(batch, retried);
        assertEquals(0, store.published(old));
        assertEquals(0, store.retry(old));
        sink.send(retried);
        assertEquals(1, store.published(replacement));
        assertEquals(0, pending());
        var records = readFromBeginning(2);
        assertEquals(records.getFirst(), records.getLast());
    }

    private int pending() {
        return sql.queryForObject("""
                select count(*) from inventory_outbox_test.inventory_outbox where published_at is null
                """, Integer.class);
    }

    private void postpone(InventoryId item) {
        sql.update("""
                update inventory_outbox_test.inventory_outbox set ready_at = now() + interval '10 minutes'
                where inventory_version = 0 and store_id = ? and product_id = ?
                """, item.storeId(), item.productId());
    }

    private void makeDue() {
        sql.update("update inventory_outbox_test.inventory_outbox set ready_at = now() where published_at is null");
    }

    private List<InventoryEvent> readFromBeginning(int expected) {
        var settings = Map.<String, Object>of("bootstrap.servers", broker.getBrokersAsString(),
                "isolation.level", "read_committed", "enable.auto.commit", false);
        try (var consumer = new KafkaConsumer<>(settings, new StringDeserializer(), new StringDeserializer())) {
            var partitions = consumer.partitionsFor(TOPIC).stream()
                    .map(p -> new TopicPartition(TOPIC, p.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            var ends = consumer.endOffsets(partitions);
            var seen = new ArrayList<InventoryEvent>();
            var lanes = new HashSet<Integer>();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            do {
                for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(250))) {
                    InventoryEvent event = json.readValue(record.value(), InventoryEvent.class);
                    if (!event.storeId().equals(id.storeId()) || !event.productId().equals(id.productId())) continue;
                    var header = record.headers().lastHeader(RequestTelemetry.HEADER);
                    assertNotNull(header);
                    assertFalse(record.value().contains("correlation"));
                    if (expected == 7 && event.inventoryVersion() == 1) {
                        assertEquals("reservation-42", new String(header.value(), java.nio.charset.StandardCharsets.US_ASCII));
                    }
                    assertEquals(1, event.schemaVersion());
                    assertEquals(event.key(), record.key());
                    lanes.add(record.partition());
                    seen.add(event);
                }
                if (partitions.stream().allMatch(p -> consumer.position(p) >= ends.get(p))) break;
            } while (System.nanoTime() < deadline);
            assertEquals(expected, seen.size());
            assertEquals(1, lanes.size());
            return seen;
        }
    }
}
