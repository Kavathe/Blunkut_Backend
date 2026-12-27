package com.blinkut.inventory;

import com.blinkut.inventory.api.EvaluationController.SetupResponse;
import com.blinkut.inventory.api.NearestReserveResponse;
import com.blinkut.inventory.entity.GeoPoint;
import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.entity.Reservation.Status;
import com.blinkut.inventory.repository.InventoryRepository;
import com.blinkut.inventory.repository.StoreLocationRepository;
import com.blinkut.inventory.service.EvaluationService.User;
import com.blinkut.inventory.service.ReservationService;
import com.blinkut.inventory.service.ReservationService.Assignment;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "inventory.expiry.enabled=false", "inventory.eval.enabled=true",
        "inventory.checkout-key=test-only-checkout-internal-service-key",
        "inventory.jwt.secret-base64=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "spring.flyway.schemas=inventory_test", "spring.flyway.default-schema=inventory_test",
        "spring.jpa.properties.hibernate.default_schema=inventory_test"
})
class NearestStoreTest {
    private static final String PATH = "/api/cart/reserve/nearest";
    private static final GeoPoint ORIGIN = new GeoPoint(18.5, 73.8);
    private final String product = UUID.randomUUID().toString();
    private final String near = "A-" + product, far = "B-" + product;
    @Autowired WebApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired InventoryRepository inventory;
    @Autowired StoreLocationRepository locations;
    @Autowired ReservationService service;
    @Autowired JdbcTemplate sql;
    @Autowired TransactionTemplate transaction;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    private MockHttpServletRequestBuilder seedRequest(String store, int stock, double lat, double lon) {
        return post("/api/eval/setup").contentType("application/json").content("""
                {"store_id":"%s","product_id":"%s","stock":%d,"users":1,
                 "location":{"latitude":%s,"longitude":%s}}
                """.formatted(store, product, stock, lat, lon));
    }

    private User seed(String store, int stock, double lat, double lon) throws Exception {
        var result = mvc.perform(seedRequest(store, stock, lat, lon)).andExpect(status().isOk()).andReturn();
        return json.readValue(result.getResponse().getContentAsByteArray(), SetupResponse.class).users().getFirst();
    }

    private MockHttpServletRequestBuilder request(User buyer, String key, String location) {
        return post(PATH).contentType("application/json").header("Authorization", "Bearer " + buyer.token())
                .header("Idempotency-Key", key).content("""
                        {"product_id":"%s","qty":2,"location":%s}
                        """.formatted(product, location));
    }

    private int available(String store) {
        return inventory.findById(new InventoryId(store, product)).orElseThrow().available();
    }

    @Test
    void nearestWithTheWholeQuantityWinsAndCheckoutConfirmsOnlyThatStore() throws Exception {
        var buyer = seed(near, 1, 18.50, 73.80);
        seed(far, 2, 18.55, 73.80);
        seed("C-" + product, 8, 19.50, 73.80);
        var result = mvc.perform(request(buyer, "hold", json.writeValueAsString(ORIGIN)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.store_id").value(far))
                .andReturn().getResponse().getContentAsByteArray();
        var hold = json.readValue(result, NearestReserveResponse.class);
        assertEquals(Status.CONFIRMED, service.confirm(hold.reservationId(), buyer.id()));
        assertEquals(1, available(near));
        assertEquals(0, available(far));
        assertEquals(8, available("C-" + product));
        assertEquals(2, sql.queryForObject("""
                select count(*) from inventory_test.inventory_outbox where store_id = ?
                 and reservation_id = ? and event_type in ('InventoryReserved','InventoryConfirmed')
                """, Integer.class, far, hold.reservationId()));
    }

    @Test
    void soldOutDoesNotConsumeKeyAndUnmappedStoresStayExplicitOnly() throws Exception {
        var buyer = seed(near, 1, 18.5, 73.8);
        seed(far, 1, 18.6, 73.8);
        inventory.seedForEvaluation("unknown-" + product, product, 10, UUID.randomUUID());
        mvc.perform(request(buyer, "retry", json.writeValueAsString(ORIGIN)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SOLD_OUT"));
        assertEquals(1, available(near));
        assertEquals(1, available(far));
        inventory.seedForEvaluation(far, product, 2, UUID.randomUUID());
        mvc.perform(request(buyer, "retry", json.writeValueAsString(ORIGIN)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.store_id").value(far));
        assertEquals(10, available("unknown-" + product));
    }

    @Test
    void retriesAfterRestockOrReleaseKeepTheOriginalAssignmentAndRejectChangedInputs() throws Exception {
        var buyer = seed(near, 0, 18.5, 73.8);
        seed(far, 2, 18.7, 73.8);
        var first = service.reserveNearest(product, ORIGIN, buyer.id(), 2, "cart");
        assertEquals(far, first.storeId());
        seed(near, 2, 18.5, 73.8);
        assertEquals(Status.RELEASED, service.release(first.reservationId(), buyer.id()));
        assertEquals(first, service.reserveNearest(product, ORIGIN, buyer.id(), 2, "cart"));
        assertThrows(ReservationService.IdempotencyConflict.class, () ->
                service.reserveNearest(product, new GeoPoint(18.51, 73.8), buyer.id(), 2, "cart"));
        assertThrows(ReservationService.IdempotencyConflict.class, () ->
                service.reserve(new InventoryId(far, product), buyer.id(), 2, "cart"));
        service.reserve(new InventoryId(far, product), buyer.id(), 1, "direct");
        assertThrows(ReservationService.IdempotencyConflict.class, () ->
                service.reserveNearest(product, ORIGIN, buyer.id(), 1, "direct"));
        assertEquals(near, service.reserveNearest(product, ORIGIN, buyer.id(), 2, "fresh").storeId());
    }

    @Test
    void greatCircleOrderingCrossesTheDateLineAndBreaksTiesByStoreId() throws Exception {
        seed(near, 1, 0, 170);
        seed(far, 1, 0, -179.99);
        assertEquals(far, service.reserveNearest(product, new GeoPoint(0.0, 179.99), "buyer", 1, null).storeId());
        seed("C-" + product, 1, 0, 170);
        assertEquals(near, service.reserveNearest(product, new GeoPoint(0.0, 171.0), "buyer", 1, null).storeId());
    }

    @Test
    void buyerAuthAndStrictCoordinatesAreRequired() throws Exception {
        mvc.perform(post(PATH).contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
        var buyer = seed(near, 3, 18.5, 73.8);
        for (String location : new String[]{"null", "{}", "{\"latitude\":0}",
                "{\"latitude\":91,\"longitude\":1}", "{\"latitude\":0,\"longitude\":-181}",
                "{\"latitude\":\"18.5\",\"longitude\":1}", "{\"latitude\":0,\"longitude\":true}",
                "{\"latitude\":0,\"longitude\":0,\"extra\":3}"}) {
            mvc.perform(request(buyer, "bad", location)).andExpect(status().isBadRequest());
        }
        mvc.perform(seedRequest(near, 10, -91, 0)).andExpect(status().isBadRequest());
        assertEquals(3, available(near));
    }

    @Test
    void failedSeedWithActiveHoldCannotMoveTheStore() throws Exception {
        seed(near, 3, 18.5, 73.8);
        service.reserveNearest(product, ORIGIN, "buyer", 1, null);
        mvc.perform(seedRequest(near, 9, 20, 10)).andExpect(status().isConflict());
        assertEquals(ORIGIN, locations.findById(near).orElseThrow().location());
        assertEquals(2, available(near));
    }

    @Test
    void explicitAndNearestReservationsCompeteForTheSameLastUnit() throws Exception {
        seed(near, 1, 18.5, 73.8);
        seed(far, 1, 19, 74);
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var explicit = pool.submit(() -> {
                gate.await(5, TimeUnit.SECONDS);
                try {
                    service.reserve(new InventoryId(near, product), "fixed", 1, null);
                    return true;
                } catch (ReservationService.StockUnavailable soldOut) {
                    return false;
                }
            });
            var nearest = pool.submit(() -> {
                gate.await(5, TimeUnit.SECONDS);
                return service.reserveNearest(product, ORIGIN, "auto", 1, null);
            });
            boolean fixedWon = explicit.get(10, TimeUnit.SECONDS);
            assertEquals(fixedWon ? far : near, nearest.get(10, TimeUnit.SECONDS).storeId());
            assertEquals(0, available(near));
            assertEquals(fixedWon ? 0 : 1, available(far));
        }
    }

    @Test
    void transactionRollbackRestoresStockAndRemovesTheKeyAndEvent() throws Exception {
        seed(near, 1, 18.5, 73.8);
        var abandoned = transaction.execute(tx -> {
            var assigned = service.reserveNearest(product, ORIGIN, "buyer", 1, product);
            inventory.flush();
            tx.setRollbackOnly();
            return assigned;
        });
        assertNotNull(abandoned);
        assertEquals(1, available(near));
        assertEquals(0, sql.queryForObject("""
                select count(*) from inventory_test.inventory_outbox where reservation_id = ?
                """, Integer.class, abandoned.reservationId()));
        var next = service.reserveNearest(product, ORIGIN, "buyer", 1, product);
        assertNotEquals(abandoned.reservationId(), next.reservationId());
    }

    @Test
    void simultaneousBuyersExhaustNearThenFarWithoutOversell() throws Exception {
        seed(near, 4, 18.5, 73.8);
        seed(far, 3, 18.7, 73.8);
        var ids = new HashSet<UUID>();
        int atNear = 0, atFar = 0;
        for (var assigned : race(40, false)) {
            if (assigned == null) continue;
            assertTrue(ids.add(assigned.reservationId()));
            if (near.equals(assigned.storeId())) atNear++;
            else if (far.equals(assigned.storeId())) atFar++;
            else fail("Unknown store");
        }
        assertEquals(4, atNear);
        assertEquals(3, atFar);
        assertEquals(0, available(near) + available(far));
        assertEquals(7, sql.queryForObject("""
                select count(*) from inventory_test.inventory_outbox
                 where product_id = ? and event_type = 'InventoryReserved'
                """, Integer.class, product));
    }

    @Test
    void concurrentRetriesNeverCreateASecondHoldAtTheFallbackStore() throws Exception {
        seed(near, 1, 18.5, 73.8);
        seed(far, 3, 18.7, 73.8);
        var results = race(16, true);
        assertEquals(1, new HashSet<>(results).size());
        assertEquals(near, results.getFirst().storeId());
        assertEquals(3, available(far));
    }

    private ArrayList<Assignment> race(int count, boolean retry) throws Exception {
        var barrier = new CyclicBarrier(count);
        var results = new ArrayList<Assignment>();
        try (var pool = Executors.newFixedThreadPool(count)) {
            var futures = new ArrayList<Future<Assignment>>();
            for (int i = 0; i < count; i++) {
                String buyer = retry ? product : "buyer-" + i;
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try {
                        return service.reserveNearest(product, ORIGIN, buyer, 1, product);
                    } catch (ReservationService.StockUnavailable soldOut) {
                        return null;
                    }
                }));
            }
            for (var future : futures) results.add(future.get(15, TimeUnit.SECONDS));
        }
        return results;
    }
}
