package com.blinkut.checkout;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import static com.blinkut.checkout.PaymentEvent.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {
        "checkout.jwt-secret-base64=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "checkout.webhook-secret=test-only", "checkout.inventory-key=test-only-checkout-internal-service-key",
        "checkout.worker-enabled=false", "checkout.outbox.enabled=true",
        "checkout.outbox.initial-delay-ms=3600000",
        "spring.flyway.schemas=checkout_outbox_test", "spring.flyway.default-schema=checkout_outbox_test",
        "spring.jpa.properties.hibernate.default_schema=checkout_outbox_test",
        "logging.level.kafka=WARN", "logging.level.org.apache.kafka=WARN"
})
@EmbeddedKafka(partitions = 3, topics = "blinkut.orders.v1")
@DirtiesContext
class OrderOutboxTest {
    private static final String TOPIC = "blinkut.orders.v1";
    @Autowired CheckoutStore store;
    @Autowired OrderOutboxStore outbox;
    @Autowired OrderOutboxPublisher publisher;
    @Autowired TransactionTemplate transaction;
    @Autowired JdbcTemplate sql;
    @Autowired EmbeddedKafkaBroker broker;
    @Autowired ObjectMapper json;

    @BeforeEach
    void setup() {
        sql.execute("truncate table checkout_outbox_test.order_outbox, checkout_outbox_test.payment_event, "
                + "checkout_outbox_test.mock_payment, checkout_outbox_test.checkout_order");
    }

    private CheckoutStore.Work paidOrFailed(PaymentEvent.Outcome outcome) {
        UUID id = store.start("buyer-1", UUID.randomUUID().toString(), UUID.randomUUID()).id();
        store.accept(new PaymentEvent(UUID.randomUUID(), id, outcome));
        return store.claimWork().getFirst();
    }

    private UUID cancelledThenRefunded() {
        var work = paidOrFailed(FAILED);
        store.settle(work, InventoryClient.State.RELEASED);
        store.settle(work, InventoryClient.State.RELEASED);
        store.accept(new PaymentEvent(UUID.randomUUID(), work.id(), SUCCESS));
        store.refund(work.id());
        store.refund(work.id());
        return work.id();
    }

    @Test
    void rollbackCannotLeaveAnEventOrAConfirmedOrder() {
        var work = paidOrFailed(SUCCESS);
        transaction.executeWithoutResult(tx -> {
            store.settle(work, InventoryClient.State.CONFIRMED);
            assertEquals(1, count());
            tx.setRollbackOnly();
        });
        assertEquals(0, count());
        assertEquals(CheckoutOrder.Status.CONFIRMING, store.read(work.id(), "buyer-1").status());
        store.settle(work, InventoryClient.State.CONFIRMED);
        store.settle(work, InventoryClient.State.CONFIRMED);
        assertEquals(1, count());
    }

    @Test
    void aLeaseProtectsOnlyItsOrderAndAStalePublisherCannotAcknowledge() {
        UUID order = cancelledThenRefunded();
        UUID first = UUID.randomUUID();
        var initial = outbox.claim(first);
        assertEquals(1, initial.size());
        assertEquals(order, initial.getFirst().orderId());
        assertTrue(outbox.claim(UUID.randomUUID()).isEmpty());
        var another = paidOrFailed(SUCCESS);
        store.settle(another, InventoryClient.State.CONFIRMED);
        assertEquals(another.id(), outbox.claim(UUID.randomUUID()).getFirst().orderId());
        sql.update("update checkout_outbox_test.order_outbox set ready_at=now() where claim_id=?", first);
        UUID second = UUID.randomUUID();
        assertEquals(initial, outbox.claim(second));
        assertEquals(0, outbox.published(first));
        assertEquals(1, outbox.published(second));
        assertTrue(outbox.claim(UUID.randomUUID()).getFirst().payload().contains("OrderRefunded"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void brokerFailureDefersAnUnchangedEvent() {
        var work = paidOrFailed(SUCCESS);
        store.settle(work, InventoryClient.State.EXPIRED);
        assertEquals(0, count());
        store.refund(work.id());
        KafkaTemplate<String,String> failing = mock(KafkaTemplate.class);
        when(failing.send(any(org.apache.kafka.clients.producer.ProducerRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("offline")));
        assertEquals(0, new OrderOutboxPublisher(outbox, failing, TOPIC).publishNext());
        assertEquals(1, sql.queryForObject("""
                select count(*) from checkout_outbox_test.order_outbox
                where attempts=1 and claim_id is null and published_at is null and ready_at > now()
                """, Integer.class));
        assertEquals(CheckoutOrder.Status.REFUNDED, store.read(work.id(), "buyer-1").status());
    }

    @Test
    void kafkaReceivesBothOutcomesWithSameKeyAndIncreasingSequence() {
        UUID order;
        try (var ignored = org.slf4j.MDC.putCloseable(RequestTelemetry.ID, "kafka-42")) {
            order = cancelledThenRefunded();
        }
        assertEquals(2, count());
        assertEquals(1, publisher.publishNext());
        assertEquals(1, publisher.publishNext());
        assertEquals(0, publisher.publishNext());
        var config = Map.<String,Object>of("bootstrap.servers", broker.getBrokersAsString(), "enable.auto.commit", false);
        try (var consumer = new KafkaConsumer<>(config, new StringDeserializer(), new StringDeserializer())) {
            var partitions = consumer.partitionsFor(TOPIC).stream()
                    .map(p -> new TopicPartition(TOPIC, p.partition())).toList();
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            List<OrderEvent> events = new ArrayList<>();
            long until = System.nanoTime() + Duration.ofSeconds(8).toNanos();
            while (events.size() < 2 && System.nanoTime() < until) {
                for (var record : consumer.poll(Duration.ofMillis(250))) {
                    assertEquals(order.toString(), record.key());
                    assertEquals("kafka-42", new String(record.headers().lastHeader(RequestTelemetry.HEADER).value(),
                            java.nio.charset.StandardCharsets.US_ASCII));
                    assertFalse(record.value().contains("kafka-42"));
                    events.add(json.readValue(record.value(), OrderEvent.class));
                }
            }
            assertEquals(List.of("OrderCancelled", "OrderRefunded"), events.stream().map(OrderEvent::eventType).toList());
            assertEquals(List.of(1, 2), events.stream().map(OrderEvent::orderSequence).toList());
            assertNotEquals(events.getFirst().eventId(), events.getLast().eventId());
        }
    }

    private int count() {
        return sql.queryForObject("select count(*) from checkout_outbox_test.order_outbox", Integer.class);
    }
}
