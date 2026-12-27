package com.blinkut.inventory;

import com.blinkut.inventory.api.EvaluationController.SetupResponse;
import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.repository.InventoryRepository;
import com.blinkut.inventory.service.EvaluationService.User;
import com.blinkut.inventory.service.ReservationService;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "inventory.expiry.enabled=false",
        "inventory.eval.enabled=true",
        "inventory.checkout-key=test-only-checkout-internal-service-key",
        "inventory.jwt.secret-base64=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "spring.flyway.schemas=inventory_test",
        "spring.flyway.default-schema=inventory_test",
        "spring.jpa.properties.hibernate.default_schema=inventory_test"
})
class EvaluationApiTest {
    @Autowired WebApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired JwtDecoder decoder;
    @Autowired InventoryRepository inventory;
    @Autowired ReservationService reservations;
    @Autowired JdbcTemplate sql;
    private final InventoryId id = new InventoryId("eval-" + UUID.randomUUID(), "P001");
    private MockMvc mvc;

    @BeforeEach
    void buildMvc() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    private MockHttpServletRequestBuilder setup(int stock, int users) {
        return post("/api/eval/setup").contentType(MediaType.APPLICATION_JSON).content("""
                {"store_id":"%s","product_id":"P001","stock":%d,"users":%d}
                """.formatted(id.storeId(), stock, users));
    }

    private SetupResponse seed(int stock, int users) throws Exception {
        byte[] body = mvc.perform(setup(stock, users)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsByteArray();
        var response = json.readValue(body, SetupResponse.class);
        assertEquals(users, response.users().size());
        return response;
    }

    private MockHttpServletRequestBuilder reserve(String token) {
        return post("/api/cart/reserve").contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + token).header("Idempotency-Key", "same-key")
                .content("""
                        {"store_id":"%s","product_id":"P001","qty":1}
                        """.formatted(id.storeId()));
    }

    @Test
    void issuesDistinctScopedTokensAndCommitsOneSeedSnapshot() throws Exception {
        var users = seed(5, 3).users();
        assertEquals(3L, users.stream().map(User::id).distinct().count());
        for (User user : users) {
            var jwt = decoder.decode(user.token());
            assertEquals(user.id(), jwt.getSubject());
            assertEquals("blinkut-eval", jwt.getClaimAsString("iss"));
            assertTrue(jwt.getAudience().contains("blinkut-catalog"));
            assertTrue(jwt.getAudience().contains("blinkut-checkout"));
            assertTrue(jwt.getAudience().contains("blinkut-notifications"));
            assertEquals("inventory:reserve catalog:read checkout:order notifications:read",
                    jwt.getClaimAsString("scope"));
            assertEquals(3600, jwt.getExpiresAt().getEpochSecond() - jwt.getIssuedAt().getEpochSecond());
            assertTrue(jwt.getExpiresAt().isAfter(Instant.now()));
        }
        assertEquals(5, inventory.findById(id).orElseThrow().available());
        assertEquals(1, sql.queryForObject("""
                select count(*) from inventory_test.inventory_outbox
                where store_id = ? and product_id = ? and event_type = 'InventorySeeded'
                  and reservation_id is null and available = 5 and qty = 5 and inventory_version = 0
                """, Integer.class, id.storeId(), id.productId()));
    }

    @Test
    void sameKeyAcrossTwoBuyersCreatesSeparateHoldsAndOwnRetriesReplay() throws Exception {
        var users = seed(2, 3).users();
        for (User user : users.subList(0, 2)) {
            String first = mvc.perform(reserve(user.token()).header("X-User-Id", "spoof"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            mvc.perform(reserve(user.token())).andExpect(status().isOk()).andExpect(content().string(first));
            assertEquals(1, sql.queryForObject("""
                    select count(*) from inventory_test.reservation where store_id = ? and user_id = ?
                    """, Integer.class, id.storeId(), user.id()));
        }
        mvc.perform(reserve(users.get(2).token())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOLD_OUT"));
        assertEquals(2, inventory.findById(id).orElseThrow().reserved());
    }

    @Test
    void settlementRequiresServiceCredentialAndOriginalBuyer() throws Exception {
        var people = seed(1, 2).users();
        User buyer = people.getFirst();
        UUID id = reservations.reserve(this.id, buyer.id(), 1);
        String url = "/internal/reservations/" + id + "/";
        String key = "test-only-checkout-internal-service-key";
        String body = "{\"buyer\":\"" + buyer.id() + "\"}";
        mvc.perform(post(url + "confirm").header("Authorization", "Bearer " + buyer.token())
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
        mvc.perform(post(url + "release").header("X-Checkout-Key", "invalid")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isUnauthorized());
        mvc.perform(post(url + "check").header("X-Checkout-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"buyer\":\"" + people.getLast().id() + "\"}"))
                .andExpect(status().isNotFound());
        for (String action : new String[]{"check", "confirm", "confirm", "release"}) {
            mvc.perform(post(url + action).header("X-Checkout-Key", key)
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value(action.equals("check") ? "ACTIVE" : "CONFIRMED"));
        }
    }

    @Test
    void damagedSignatureCannotAllocateStock() throws Exception {
        String jwt = seed(1, 1).users().getFirst().token();
        int index = jwt.lastIndexOf('.') + 1;
        String invalid = jwt.substring(0, index) + (jwt.charAt(index) == 'A' ? 'B' : 'A') + jwt.substring(index + 1);
        mvc.perform(reserve(invalid)).andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        assertEquals(1, inventory.findById(id).orElseThrow().available());
    }

    @Test
    void rejectsBadInputsWithoutSeeding() throws Exception {
        for (var request : new MockHttpServletRequestBuilder[]{
                setup(-1, 1), setup(2, 0), setup(2, 50001),
                post("/api/eval/setup").contentType(MediaType.APPLICATION_JSON).content("{}")}) {
            mvc.perform(request).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        assertFalse(inventory.existsById(id));
    }

    @Test
    void zeroStockAndSafeReseedingPreserveVersionOrder() throws Exception {
        var user = seed(0, 1).users().getFirst();
        mvc.perform(reserve(user.token())).andExpect(status().isConflict());
        seed(3, 1);
        UUID hold = reservations.reserve(id, user.id(), 1);
        mvc.perform(setup(10, 1)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ACTIVE_RESERVATIONS"));
        assertEquals(2, inventory.findById(id).orElseThrow().available());
        reservations.release(hold, user.id());
        seed(7, 1);
        var stock = inventory.findById(id).orElseThrow();
        assertEquals(7, stock.available());
        assertEquals(4L, stock.version());
        assertEquals(5, sql.queryForObject(
                "select count(*) from inventory_test.inventory_outbox where store_id = ?", Integer.class, id.storeId()));
    }

    @Test
    void failedOutboxInsertRollsBackStockReset() {
        UUID event = UUID.randomUUID();
        inventory.seedForEvaluation(id.storeId(), id.productId(), 4, event);
        assertThrows(DataIntegrityViolationException.class,
                () -> inventory.seedForEvaluation(id.storeId(), id.productId(), 8, event));
        var stock = inventory.findById(id).orElseThrow();
        assertEquals(4, stock.available());
        assertEquals(0L, stock.version());
    }
}
