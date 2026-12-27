package com.blinkut.catalog;

import com.blinkut.catalog.projection.InventoryListener;
import com.blinkut.catalog.read.CatalogCache;
import com.blinkut.catalog.read.ProductRepository;
import com.blinkut.catalog.read.RestockService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.crypto.spec.SecretKeySpec;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        // Give a cold Redis client time to initialize on shared CI workers.
        "spring.data.redis.connect-timeout=2s", "spring.data.redis.timeout=2s",
        "catalog.generation=integration", "catalog.cache.ttl-ms=10000",
        "catalog.jwt.issuer=blinkut-eval", "catalog.jwt.secret-base64=" + CatalogIntegrationTest.KEY,
        "spring.kafka.producer.key-serializer=org.apache.kafka.common.serialization.StringSerializer",
        "spring.kafka.producer.value-serializer=org.apache.kafka.common.serialization.StringSerializer",
        "logging.level.kafka=WARN", "logging.level.org.apache.kafka=WARN"
})
@EmbeddedKafka(partitions = 3, topics = "blinkut.inventory.v1",
        brokerProperties = {"offsets.topic.replication.factor=1", "offsets.topic.num.partitions=1"})
@DirtiesContext
class CatalogIntegrationTest {
    static final String KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";
    static final String TOPIC = "blinkut.inventory.v1";
    final String store = "store-" + UUID.randomUUID();
    final String url = "/api/stores/" + store + "/products";
    final String restockUrl = "/api/stores/" + store + "/restock-suggestions";
    final String cacheKey = "catalog:integration:store:" + store;
    @Autowired WebApplicationContext context;
    @Autowired InventoryListener listener;
    @Autowired ProductRepository repository;
    @Autowired CatalogCache cache;
    @Autowired RestockService restock;
    @Autowired JdbcTemplate sql;
    @Autowired StringRedisTemplate redis;
    @Autowired ObjectMapper json;
    @Autowired TransactionTemplate transactions;
    @Autowired KafkaTemplate<String, String> kafka;
    MockMvc mvc;

    @BeforeEach
    void init() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    private String token(String audience, String scope) {
        var encoder = NimbusJwtEncoder.withSecretKey(new SecretKeySpec(Base64.getDecoder().decode(KEY), "HmacSHA256"))
                .algorithm(MacAlgorithm.HS256).build();
        var claims = JwtClaimsSet.builder().issuer("blinkut-eval").audience(List.of(audience))
                .subject("buyer").expiresAt(Instant.now().plusSeconds(120)).claim("scope", scope).build();
        return "Bearer " + encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }

    private ConsumerRecord<String, String> event(String product, int version, int available) {
        String key = enc(store) + "." + enc(product);
        String value = """
                {"schema_version":1,"event_id":"%s","event_type":"%s","store_id":"%s","product_id":"%s",
                 "inventory_version":%d,"reservation_id":%s,"qty":%d,"available":%d,
                 "occurred_at":"2026-12-25T10:00:00Z"}
                """.formatted(UUID.randomUUID(), version == 0 ? "InventorySeeded" : "InventoryReserved",
                store, product, version, version == 0 ? "null" : "\"" + UUID.randomUUID() + "\"",
                version == 0 ? available : 1, available);
        return new ConsumerRecord<>(TOPIC, 0, version, key, value);
    }

    private String enc(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void committedKafkaRecordsInvalidateCachedEmptyResults() throws Exception {
        String auth = token("blinkut-catalog", "catalog:read");
        mvc.perform(get(url).header("Authorization", auth)).andExpect(status().isOk())
                .andExpect(jsonPath("$.products").isEmpty());
        assertTrue(redis.opsForHash().hasKey(cacheKey, "data"));
        var record = event("P001", 0, 5);
        kafka.send(TOPIC, record.key(), record.value()).get(15, TimeUnit.SECONDS);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertEquals(1, repository.products(store).size());
            assertFalse(redis.hasKey(cacheKey));
        });
        mvc.perform(get(url).header("Authorization", auth))
                .andExpect(status().isOk()).andExpect(jsonPath("$.store_id").value(store))
                .andExpect(jsonPath("$.products[0].product_id").value("P001"))
                .andExpect(jsonPath("$.products[0].available").value(5))
                .andExpect(jsonPath("$.products[0].inventory_version").value(0));
    }

    @Test
    void batchAndRedeliveryKeepTheLatestVersionIncludingSoldOut() {
        var seed = event("P001", 0, 2);
        var last = event("P001", 2, 0);
        listener.consume(List.of(last, seed, last, event("P002", 0, 10)));
        var first = cache.products(store);
        assertEquals(2, first.products().size());
        assertEquals(0, first.products().getFirst().available());
        assertEquals(2, first.products().getFirst().inventoryVersion());
        listener.consume(List.of(last, seed, event("P001", 1, 1)));
        assertEquals(first, cache.products(store));
        assertEquals(0, repository.products(store).getFirst().available());
        assertEquals(1, sql.queryForObject("select count(*) from catalog_integration.catalog_inbox where event_id=?",
                Integer.class, UUID.fromString(json.readTree(last.value()).path("event_id").stringValue())));
    }

    @Test
    void rejectedRecordIsTrackedAndDoesNotBlockFollowingSnapshot() {
        long offset = UUID.randomUUID().getLeastSignificantBits() & Long.MAX_VALUE;
        var malformed = new ConsumerRecord<>(TOPIC, 2, offset, "bad", "{broken");
        var wrongKey = new ConsumerRecord<>(TOPIC, 2, offset + 1, "bad", event("P001", 4, 95).value());
        listener.consume(List.of(malformed, malformed, wrongKey, event("P001", 0, 5)));
        assertEquals(5, repository.products(store).getFirst().available());
        assertEquals(2, sql.queryForObject("""
                select count(*) from catalog_integration.catalog_rejected
                where topic=? and partition_id=2 and record_offset in (?,?)
                """, Integer.class, TOPIC, offset, offset + 1));
    }

    @Test
    void rollbackLeavesNoInboxMarkerAndRedeliveryWorks() {
        var record = event("P001", 0, 4);
        UUID id = UUID.fromString(json.readTree(record.value()).path("event_id").stringValue());
        transactions.executeWithoutResult(tx -> {
            listener.consume(List.of(record));
            tx.setRollbackOnly();
        });
        assertTrue(repository.products(store).isEmpty());
        assertEquals(0, sql.queryForObject("select count(*) from catalog_integration.catalog_inbox where event_id=?",
                Integer.class, id));
        listener.consume(List.of(record));
        assertEquals(4, cache.products(store).products().getFirst().available());
    }

    @Test
    void concurrentInvalidationFencesLateCacheFill() throws Exception {
        listener.consume(List.of(event("P001", 0, 4)));
        var slow = mock(ProductRepository.class);
        var read = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(slow.products(store)).thenAnswer(invocation -> {
            var stale = repository.products(store);
            read.countDown();
            assertTrue(resume.await(8, TimeUnit.SECONDS));
            return stale;
        });
        var replica = new CatalogCache(redis, slow, json, new CatalogApplication.Settings("integration"), 10000);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var inFlight = pool.submit(() -> replica.products(store));
            try {
                assertTrue(read.await(5, TimeUnit.SECONDS));
                listener.consume(List.of(event("P001", 1, 3)));
            } finally {
                resume.countDown();
            }
            assertEquals(4, inFlight.get(10, TimeUnit.SECONDS).products().getFirst().available());
        }
        assertFalse(redis.hasKey(cacheKey));
        assertEquals(3, cache.products(store).products().getFirst().available());
    }

    @Test
    void simultaneousMissesShareOneReadAndInvalidationStartsANewGeneration() throws Exception {
        listener.consume(List.of(event("P001", 0, 8)));
        var slow = mock(ProductRepository.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(slow.products(store)).thenAnswer(invocation -> {
            var rows = repository.products(store);
            if (entered.getCount() > 0) {
                entered.countDown();
                assertTrue(release.await(8, TimeUnit.SECONDS));
            }
            return rows;
        });
        var replica = new CatalogCache(redis, slow, json, new CatalogApplication.Settings("integration"), 10000);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var leader = pool.submit(() -> replica.products(store));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var follower = pool.submit(() -> replica.products(store));
                // A second query on the same generation would complete immediately.
                assertThrows(java.util.concurrent.TimeoutException.class, () -> follower.get(300, TimeUnit.MILLISECONDS));
                verify(slow, times(1)).products(store);
                listener.consume(List.of(event("P001", 1, 7)));
                var after = pool.submit(() -> replica.products(store));
                assertEquals(7, after.get(3, TimeUnit.SECONDS).products().getFirst().available());
                release.countDown();
                assertEquals(8, follower.get(3, TimeUnit.SECONDS).products().getFirst().available());
            } finally {
                release.countDown();
            }
            assertEquals(8, leader.get(3, TimeUnit.SECONDS).products().getFirst().available());
            assertEquals(7, replica.products(store).products().getFirst().available());
            verify(slow, times(2)).products(store);
        }
    }

    @Test
    void storeIsolationAndCacheHitDoNotNeedInventory() {
        listener.consume(List.of(event("P001", 0, 5)));
        var listing = cache.products(store);
        assertTrue(cache.products(store + "-other").products().isEmpty());
        var unused = mock(ProductRepository.class);
        var replica = new CatalogCache(redis, unused, json, new CatalogApplication.Settings("integration"), 10000);
        assertEquals(listing, replica.products(store));
        verifyNoInteractions(unused);
    }

    @Test
    void enforcesAudienceAndReadScope() throws Exception {
        mvc.perform(get(url)).andExpect(status().isUnauthorized());
        mvc.perform(get(url).header("Authorization", token("blinkut-inventory", "catalog:read")))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(url).header("Authorization", token("blinkut-catalog", "inventory:reserve")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/stores/" + "x".repeat(65) + "/products")
                .header("Authorization", token("blinkut-catalog", "catalog:read"))).andExpect(status().isBadRequest());
    }

    private ConsumerRecord<String, String> movement(String storeId, String product, long version, int available,
                                                    String type, int qty, Instant occurredAt, UUID reservation) {
        String payload = """
                {"schema_version":1,"event_id":"%s","event_type":"%s","store_id":"%s","product_id":"%s",
                 "inventory_version":%d,"reservation_id":%s,"qty":%d,"available":%d,"occurred_at":"%s"}
                """.formatted(UUID.randomUUID(), type, storeId, product, version,
                        reservation == null ? "null" : "\"" + reservation + "\"", qty, available, occurredAt);
        return new ConsumerRecord<>(TOPIC, 0, version, enc(storeId) + "." + enc(product), payload);
    }

    private ConsumerRecord<String, String> sale(String product, long version, int available, int qty) {
        return movement(store, product, version, available, "InventoryConfirmed", qty,
                Instant.now().minusSeconds(5), UUID.randomUUID());
    }

    @Test
    void restockCountsUnitsFromEveryConfirmationAndNeverCountsReplayTwice() throws Exception {
        var first = sale("milk", 2, 5, 3);
        var second = sale("milk", 4, 3, 2);
        var batch = List.of(second, event("milk", 0, 8), first, second, event("milk", 5, 2),
                event("pear", 0, 9), sale("apple", 1, 0, 2));
        listener.consume(batch);
        listener.consume(batch);
        String operator = token("blinkut-catalog", "restock:read");
        mvc.perform(get(restockUrl).header("Authorization", operator))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.store_id").value(store)).andExpect(jsonPath("$.as_of").isString())
                .andExpect(jsonPath("$.window_minutes").value(60)).andExpect(jsonPath("$.cover_minutes").value(120))
                .andExpect(jsonPath("$.products.length()").value(3))
                .andExpect(jsonPath("$.products[0].product_id").value("milk"))
                .andExpect(jsonPath("$.products[0].units_sold").value(5))
                .andExpect(jsonPath("$.products[0].units_per_hour").value(5.0))
                .andExpect(jsonPath("$.products[0].target_stock").value(10))
                .andExpect(jsonPath("$.products[0].available").value(2))
                .andExpect(jsonPath("$.products[0].inventory_version").value(5))
                .andExpect(jsonPath("$.products[0].suggested_qty").value(8))
                .andExpect(jsonPath("$.products[1].suggested_qty").value(4))
                .andExpect(jsonPath("$.products[2].suggested_qty").value(0));
        assertFalse(redis.hasKey(cacheKey));
        var milk = cache.products(store).products().stream().filter(p -> p.productId().equals("milk"))
                .findFirst().orElseThrow();
        assertEquals(2, milk.available());
    }

    @Test
    void onlySettledSalesCountAndStoreIsolationAndEventTimeAreRespected() {
        Instant now = Instant.now().minusSeconds(2);
        listener.consume(List.of(
                event("P", 0, 25), event("P", 1, 24),
                movement(store, "P", 2, 25, "InventoryReleased", 1, now, UUID.randomUUID()),
                movement(store, "P", 3, 25, "InventoryExpired", 2, now, UUID.randomUUID()),
                movement(store, "P", 4, 21, "InventoryConfirmed", 4, now.minusSeconds(3700), UUID.randomUUID()),
                movement(store, "P", 5, 2, "InventoryConfirmed", 19, now.plusSeconds(3600), UUID.randomUUID()),
                movement(store + "-other", "P", 1, 0, "InventoryConfirmed", 20, now, UUID.randomUUID())));
        var product = restock.suggest(store).products().getFirst();
        assertEquals(0, product.unitsSold());
        assertEquals(0, product.suggestedQty());
        assertEquals(20, restock.suggest(store + "-other").products().getFirst().unitsSold());
    }

    @Test
    void lateConfirmationCountsWithoutRevertingStockAndAReseedStartsANewBaseline() {
        listener.consume(List.of(event("P", 9, 3)));
        listener.consume(List.of(sale("P", 2, 40, 12), sale("P", 7, 4, 2)));
        var early = restock.suggest(store).products().getFirst();
        assertEquals(14, early.unitsSold());
        assertEquals(3, early.available());
        listener.consume(List.of(movement(store, "P", 5, 6, "InventorySeeded", 6, Instant.now(), null)));
        listener.consume(List.of(event("P", 0, 60), sale("P", 4, 39, 1)));
        var fresh = restock.suggest(store).products().getFirst();
        assertEquals(2, fresh.unitsSold());
        assertEquals(1, fresh.suggestedQty());
        assertEquals(9, fresh.inventoryVersion());
    }

    @Test
    void timeWindowExcludesItsLowerBoundAndIncludesItsUpperBound() {
        Instant end = Instant.parse("2026-12-25T12:00:00Z");
        listener.consume(List.of(
                movement(store, "P", 1, 11, "InventoryConfirmed", 10, end.minusSeconds(3600), UUID.randomUUID()),
                movement(store, "P", 2, 8, "InventoryConfirmed", 3, end, UUID.randomUUID()),
                movement(store, "P", 3, 0, "InventoryConfirmed", 8, end.plusSeconds(1), UUID.randomUUID())));
        assertEquals(3, repository.stockAndSales(store, end.minusSeconds(3600), end).getFirst().getUnitsSold());
        assertEquals(0, repository.stockAndSales(store, end.plusSeconds(1), end.plusSeconds(3601))
                .getFirst().getUnitsSold());
    }

    @Test
    void rollingBackThePollAlsoRollsBackDemandAndAllowsRedelivery() {
        var sale = sale("P", 3, 0, 4);
        listener.consume(List.of(event("P", 0, 4)));
        transactions.executeWithoutResult(tx -> {
            listener.consume(List.of(sale));
            tx.setRollbackOnly();
        });
        assertEquals(0, restock.suggest(store).products().getFirst().unitsSold());
        listener.consume(List.of(sale));
        assertEquals(4, restock.suggest(store).products().getFirst().unitsSold());
    }

    @Test
    void kafkaDuplicatesAndARepeatedReservationDoNotMultiplySales() throws Exception {
        var hold = UUID.randomUUID();
        Instant when = Instant.now().minusSeconds(3);
        var sale = movement(store, "P", 2, 1, "InventoryConfirmed", 7, when, hold);
        var sameReservation = movement(store, "P", 2, 1, "InventoryConfirmed", 7, when, hold);
        for (var row : List.of(sale, sale, sameReservation, event("P", 3, 0))) {
            kafka.send(TOPIC, row.key(), row.value()).get(15, TimeUnit.SECONDS);
        }
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            var projected = restock.suggest(store).products();
            assertEquals(1, projected.size());
            assertEquals(3, projected.getFirst().inventoryVersion());
            assertEquals(7, projected.getFirst().unitsSold());
        });
    }

    @Test
    void buyersCannotSeeTheOperatorReportAndEmptyStoresReturnEmptyLists() throws Exception {
        mvc.perform(get(restockUrl)).andExpect(status().isUnauthorized());
        mvc.perform(get(restockUrl).header("Authorization", token("blinkut-catalog", "catalog:read")))
                .andExpect(status().isForbidden());
        mvc.perform(get(restockUrl).header("Authorization", token("blinkut-inventory", "restock:read")))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(restockUrl).header("Authorization", token("blinkut-catalog", "restock:read")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.products").isEmpty());
        mvc.perform(get("/api/stores/" + "s".repeat(65) + "/restock-suggestions")
                .header("Authorization", token("blinkut-catalog", "restock:read")))
                .andExpect(status().isBadRequest());
    }
}
