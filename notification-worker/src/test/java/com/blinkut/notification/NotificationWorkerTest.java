package com.blinkut.notification;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;

import static com.blinkut.notification.NotificationStore.Result.*;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "notifications.jwt-secret-base64=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "spring.flyway.schemas=notification_test", "spring.flyway.default-schema=notification_test",
        "spring.jpa.properties.hibernate.default_schema=notification_test",
        "spring.kafka.producer.key-serializer=org.apache.kafka.common.serialization.StringSerializer",
        "spring.kafka.producer.value-serializer=org.apache.kafka.common.serialization.StringSerializer",
        "spring.kafka.consumer.group-id=notification-test",
        "logging.level.kafka=WARN", "logging.level.org.apache.kafka=WARN"
})
@EmbeddedKafka(partitions = 3, topics = "blinkut.orders.v1")
@DirtiesContext
class NotificationWorkerTest {
    static final String TOPIC = "blinkut.orders.v1";
    @Autowired NotificationStore store;
    @Autowired JdbcTemplate sql;
    @Autowired WebApplicationContext context;
    @Autowired KafkaTemplate<String, String> kafka;
    @Autowired KafkaListenerEndpointRegistry listeners;
    @Autowired TransactionTemplate tx;
    private MockMvc mvc;
    private final String order = UUID.randomUUID().toString();
    private final String event = UUID.randomUUID().toString();

    @BeforeEach
    void setup() {
        sql.execute("truncate table notification_test.notification, notification_test.notification_dead_letter");
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    private String body() {
        return """
                {"schema_version":1,"event_id":"%s","event_type":"OrderConfirmed","order_id":"%s",
                 "order_sequence":1,"buyer_id":"ana","occurred_at":"2026-12-25T14:30:00.123456Z"}
                """.formatted(event, order);
    }

    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }

    private ConsumerRecord<byte[], byte[]> record(long offset, String body) {
        return new ConsumerRecord<>(TOPIC, 0, offset, bytes(order), bytes(body));
    }

    private int count(String table) {
        return sql.queryForObject("select count(*) from notification_test." + table, Integer.class);
    }

    @Test
    void retryAfterRollbackAndAgainAfterCommitCreatesExactlyOneItem() {
        tx.executeWithoutResult(status -> {
            assertEquals(DELIVERED, store.accept(record(1, body())));
            status.setRollbackOnly();
        });
        assertEquals(0, count("notification"));
        assertEquals(DELIVERED, store.accept(record(1, body())));
        assertEquals(DUPLICATE, store.accept(record(1, body())));
        assertEquals(DUPLICATE, store.accept(record(2, body())));
        assertEquals(1, count("notification"));
        assertEquals(0, count("notification_dead_letter"));
    }

    @Test
    void simultaneousDeliveryIsSafeAcrossReplicas() throws Exception {
        try (var pool = Executors.newFixedThreadPool(8)) {
            var futures = IntStream.range(0, 24).mapToObj(i -> pool.submit(() -> store.accept(record(i, body())))).toList();
            int inserted = 0;
            for (var future : futures) {
                var result = future.get(10, TimeUnit.SECONDS);
                if (result == DELIVERED) inserted++;
                else assertEquals(DUPLICATE, result);
            }
            assertEquals(1, inserted);
        }
        assertEquals(1, count("notification"));
    }

    @Test
    void conflictingIdentityCannotRetargetANotification() {
        assertEquals(DELIVERED, store.accept(record(1, body())));
        assertEquals(IDENTITY_CONFLICT, store.accept(record(2, body().replace("ana", "another"))));
        assertEquals(IDENTITY_CONFLICT, store.accept(record(3, body().replace(event, UUID.randomUUID().toString()))));
        assertEquals(1, store.list("ana", Long.MAX_VALUE, 10).size());
        assertTrue(store.list("another", Long.MAX_VALUE, 10).isEmpty());
        assertEquals(2, count("notification_dead_letter"));
    }

    @Test
    void invalidInputIsQuarantinedOnceAndCorrectedReplayCommitsOnce() {
        var bad = record(9, "broken");
        assertEquals(INVALID_EVENT, store.accept(bad));
        assertEquals(INVALID_EVENT, store.accept(bad));
        assertEquals(1, count("notification_dead_letter"));
        long id = sql.queryForObject("select id from notification_test.notification_dead_letter", Long.class);
        assertThrows(RuntimeException.class, () -> store.replay(id, null));
        assertEquals(0, count("notification"));
        assertEquals(DELIVERED, store.replay(id, bytes(body())));
        assertEquals(ALREADY_REPLAYED, store.replay(id, bytes(body())));
        assertEquals(DUPLICATE, store.accept(record(10, body())));
        assertEquals(1, count("notification"));
        assertArrayEquals(bytes("broken"), sql.queryForObject("""
                select original_value from notification_test.notification_dead_letter where replayed_at is not null
                """, byte[].class));
    }

    @Test
    void tombstonesWrongKeysUnknownVersionsAndInvalidTimestampsNeverReachBuyer() {
        assertEquals(INVALID_EVENT, store.accept(new ConsumerRecord<>(TOPIC, 0, 0, null, null)));
        var bad = List.of(body().replace(order, UUID.randomUUID().toString()),
                body().replace("version\":1", "version\":2"), body().replace("ana", "   "),
                body().replace("OrderConfirmed", "Other"), body().replace("2026-12-25T14:30:00.123456Z", "x"),
                body() + "{}", body().replace("sequence\":1", "sequence\":0"));
        for (int i = 0; i < bad.size(); i++) assertEquals(INVALID_EVENT, store.accept(record(i + 1, bad.get(i))));
        assertEquals(bad.size() + 1, count("notification_dead_letter"));
        assertEquals(0, count("notification"));
    }

    @Test
    void inboxIsPrivateAndCursorDoesNotRepeatTheLastItem() throws Exception {
        String cancel = body().replace("OrderConfirmed", "OrderCancelled");
        String refund = cancel.replace(event, UUID.randomUUID().toString())
                .replace("OrderCancelled", "OrderRefunded").replace("sequence\":1", "sequence\":2");
        store.accept(record(1, cancel));
        store.accept(record(2, refund));
        var ana = jwt().jwt(t -> t.subject("ana").claim("scope", "notifications:read"));
        var bob = jwt().jwt(t -> t.subject("bob").claim("scope", "notifications:read"));
        var first = store.list("ana", Long.MAX_VALUE, 1).getFirst().id();
        String path = "/api/notifications";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).with(jwt())).andExpect(status().isForbidden());
        mvc.perform(get(path).with(ana).param("limit","101")).andExpect(status().isBadRequest());
        mvc.perform(get(path).with(bob).param("buyer_id","ana")).andExpect(status().isOk())
                .andExpect(jsonPath("$.notifications").isEmpty());
        mvc.perform(get(path).with(ana).param("limit","1")).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.notifications[0].event_type").value("OrderRefunded"))
                .andExpect(jsonPath("$.notifications[0].buyer_id").doesNotExist())
                .andExpect(jsonPath("$.next_before").value((int) first));
        mvc.perform(get(path).with(ana).param("before", Long.toString(first))).andExpect(status().isOk())
                .andExpect(jsonPath("$.notifications[0].event_type").value("OrderCancelled"))
                .andExpect(jsonPath("$.notifications.length()").value(1));
    }

    @Test
    void kafkaBacklogSurvivesAStoppedListenerAndAPoisonRecord() throws Exception {
        var listener = listeners.getListenerContainer("order-inbox");
        assertNotNull(listener);
        listener.stop();
        try {
            for (String data : List.of("{", body(), body())) {
                kafka.send(TOPIC, order, data).get(10, TimeUnit.SECONDS);
            }
            assertEquals(0, count("notification"));
        } finally {
            listener.start();
        }
        // A later record on the same partition proves the duplicate was processed too.
        kafka.send(TOPIC, order, "bad").get(10, TimeUnit.SECONDS);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            assertEquals(2, count("notification_dead_letter"));
            assertEquals(1, count("notification"));
        });
    }
}
