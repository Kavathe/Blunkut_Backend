package com.blinkut.inventory;

import com.blinkut.inventory.api.ApiExceptionHandler;
import com.blinkut.inventory.api.ReservationBuyer;
import com.blinkut.inventory.api.ReservationController;
import com.blinkut.inventory.entity.Inventory;
import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.repository.InventoryRepository;
import com.blinkut.inventory.service.ReservationService;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "inventory.expiry.enabled=false",
        "inventory.eval.enabled=false",
        "inventory.jwt.secret-base64=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "spring.flyway.schemas=inventory_test",
        "spring.flyway.default-schema=inventory_test",
        "spring.jpa.properties.hibernate.default_schema=inventory_test"
})
class ReservationApiTest {
    @Autowired SecretKey keyMaterial;
    private Jwt buyer;
    private static final String PATH = "/api/cart/reserve";
    private static final String KEY = "Idempotency-Key";
    private final InventoryId id = new InventoryId("api-" + UUID.randomUUID(), "P001");
    @Autowired WebApplicationContext context;
    @Autowired InventoryRepository inventory;
    @Autowired JdbcTemplate sql;
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        buyer = token("blinkut", "blinkut-inventory", "inventory:reserve", Instant.now().plusSeconds(300));
        inventory.saveAndFlush(new Inventory(id, 2));
    }

    private Jwt token(String issuer, String audience, String scope, Instant expiry) {
        var claims = JwtClaimsSet.builder().issuer(issuer).subject("verified-buyer")
                .audience(List.of(audience)).claim("scope", scope);
        if (expiry != null) claims.expiresAt(expiry);
        var encoder = NimbusJwtEncoder.withSecretKey(keyMaterial).algorithm(MacAlgorithm.HS256).build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims.build()));
    }

    private String body(String qty) {
        return "{\"store_id\":\"" + id.storeId() + "\",\"product_id\":\"P001\",\"qty\":" + qty + "}";
    }

    private MockHttpServletRequestBuilder request(String json) {
        return post(PATH).contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + buyer.getTokenValue()).content(json);
    }

    @Test
    void replayReturnsOnlyTheOriginalIdAndCommitsOneEvent() throws Exception {
        String key = UUID.randomUUID().toString();
        String first = mvc.perform(request(body("2")).header(KEY, key))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.reservation_id").isString())
                .andReturn().getResponse().getContentAsString();
        UUID hold = sql.queryForObject("""
                select r.id from inventory_test.reservation r
                join inventory_test.inventory_outbox e on e.reservation_id = r.id
                where r.store_id = ? and r.user_id = 'verified-buyer'
                """, UUID.class, id.storeId());
        assertEquals("{\"reservation_id\":\"" + hold + "\"}", first);
        mvc.perform(request(body("2")).header(KEY, key))
                .andExpect(status().isOk()).andExpect(content().string(first));
        mvc.perform(request(body("1")).header(KEY, key))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_CONFLICT"));
        assertEquals(1, inventory.findById(id).orElseThrow().version());
    }

    @Test
    void unkeyedReservationAndSoldOutResponse() throws Exception {
        mvc.perform(request(body("2"))).andExpect(status().isOk());
        mvc.perform(request(body("1"))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SOLD_OUT"));
        assertEquals(2, inventory.findById(id).orElseThrow().reserved());
    }

    @Test
    void requiresTrustedIdentityAndIgnoresSpoofedHeaders() throws Exception {
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
                        .header("X-User-Id", "someone").content(body("1")))
                .andExpect(status().isUnauthorized()).andExpect(header().string("WWW-Authenticate", "Bearer"))
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer invalid").content(body("1")))
                .andExpect(status().isUnauthorized());
        assertEquals(2, inventory.findById(id).orElseThrow().available());
        mvc.perform(request(body("1")).header("X-User-Id", "someone"))
                .andExpect(status().isOk());
        assertEquals("verified-buyer", sql.queryForObject(
                "select user_id from inventory_test.reservation where store_id = ?", String.class, id.storeId()));
    }

    @Test
    void validationUsesPublicFieldNames() throws Exception {
        mvc.perform(request("{\"store_id\":\"  \",\"product_id\":\"" + "x".repeat(65) + "\",\"qty\":0}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.fields.store_id").exists())
                .andExpect(jsonPath("$.fields.product_id").exists())
                .andExpect(jsonPath("$.fields.qty").exists());
        for (String json : new String[]{"{}", body("-1"), body("null")}) {
            mvc.perform(request(json)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.fields.qty").exists());
        }
        mvc.perform(request(body("1").replace("P001", "P\\u0000")))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.fields.product_id").exists());
        assertEquals(0L, inventory.findById(id).orElseThrow().version());
    }

    @Test
    void rejectsMalformedUnknownAndCoercedInputsBeforeAllocation() throws Exception {
        for (String json : new String[]{"{", body("1.5"), body("\"1\""), body("2147483648"),
                body("1").replace("\"P001\"", "true"), body("1").replace("\"" + id.storeId() + "\"", "123"),
                body("1") + " {}", body("1").replace("}", ",\"qty\":2}"), body("1").replace("}", ",\"user_id\":\"other\"}")}) {
            mvc.perform(request(json)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_JSON"));
        }
        assertEquals(0L, inventory.findById(id).orElseThrow().version());
    }

    @Test
    void rejectsBlankLongAndRepeatedKeys() throws Exception {
        for (String key : new String[]{" ", "k".repeat(129)}) {
            mvc.perform(request(body("1")).header(KEY, key)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        mvc.perform(request(body("1")).header(KEY, "k1", "k2")).andExpect(status().isBadRequest());
        assertEquals(0L, inventory.findById(id).orElseThrow().version());
    }

    @Test
    void preservesHttpProtocolErrors() throws Exception {
        mvc.perform(get(PATH).header("Authorization", "Bearer " + buyer.getTokenValue())).andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("Allow", "POST"));
        mvc.perform(post(PATH).header("Authorization", "Bearer " + buyer.getTokenValue()).contentType(MediaType.TEXT_PLAIN).content(body("1")))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));
    }

    @Test
    void disabledSetupCannotModifyInventoryAndHealthRemainsPublic() throws Exception {
        mvc.perform(post("/api/eval/setup").contentType(MediaType.APPLICATION_JSON)
                .content("{\"store_id\":\"" + id.storeId() + "\",\"product_id\":\"P001\",\"stock\":9,\"users\":1}"))
                .andExpect(status().isNotFound());
        assertEquals(2, inventory.findById(id).orElseThrow().available());
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    @Test
    void rejectsInvalidClaimsAndOldDevelopmentToken() throws Exception {
        Instant future = Instant.now().plusSeconds(300);
        for (String invalid : List.of(
                "local-test-only-0000000000000000",
                token("blinkut-eval", "blinkut-inventory", "inventory:reserve", future).getTokenValue(),
                token("blinkut", "other", "inventory:reserve", future).getTokenValue(),
                token("blinkut", "blinkut-inventory", "inventory:reserve", null).getTokenValue(),
                token("blinkut", "blinkut-inventory", "inventory:reserve", Instant.now().minusSeconds(5)).getTokenValue())) {
            mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
                    .header("Authorization", "Bearer " + invalid).content(body("1")))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        }
        assertEquals(0L, inventory.findById(id).orElseThrow().version());
    }

    @Test
    void validTokenWithoutRequiredScopeGetsForbidden() throws Exception {
        Jwt other = token("blinkut", "blinkut-inventory", "catalog:read", Instant.now().plusSeconds(300));
        mvc.perform(post(PATH).contentType(MediaType.APPLICATION_JSON)
                .header("Authorization", "Bearer " + other.getTokenValue()).content(body("1")))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        assertEquals(0L, inventory.findById(id).orElseThrow().version());
    }

    // Isolate overload and database failures from the shared database.
    private MockMvc isolated(ReservationService service) {
        var controller = new ReservationController(service, new ReservationBuyer(), 1);
        var principal = new JwtAuthenticationToken(buyer, List.of(new SimpleGrantedAuthority("SCOPE_inventory:reserve")));
        return MockMvcBuilders.standaloneSetup(controller).defaultRequest(post(PATH).principal(principal))
                .setControllerAdvice(new ApiExceptionHandler()).build();
    }

    @Test
    void overloadReturnsRetryAfterAndFreesCapacity() throws Exception {
        var service = mock(ReservationService.class);
        var started = new CountDownLatch(1);
        var unblock = new CountDownLatch(1);
        when(service.reserve(id, "verified-buyer", 1, null)).thenAnswer(call -> {
            started.countDown();
            assertTrue(unblock.await(10, TimeUnit.SECONDS));
            return UUID.randomUUID();
        });
        MockMvc limited = isolated(service);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(() -> limited.perform(request(body("1"))).andExpect(status().isOk()));
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                limited.perform(request(body("1"))).andExpect(status().isTooManyRequests())
                        .andExpect(header().string("Retry-After", "1"))
                        .andExpect(jsonPath("$.code").value("OVERLOADED"));
            } finally {
                unblock.countDown();
            }
            first.get(10, TimeUnit.SECONDS);
        }
        limited.perform(request(body("1"))).andExpect(status().isOk());
        verify(service, times(2)).reserve(id, "verified-buyer", 1, null);
    }

    @Test
    void hidesFailureDetailsAndReleasesCapacityAfterExceptions() throws Exception {
        var service = mock(ReservationService.class);
        when(service.reserve(id, "verified-buyer", 1, null))
                .thenThrow(new QueryTimeoutException("sensitive detail"))
                .thenThrow(new IllegalStateException("sensitive detail"))
                .thenReturn(UUID.randomUUID());
        MockMvc limited = isolated(service);
        for (int expected : new int[]{503, 500}) {
            String response = limited.perform(request(body("1"))).andExpect(status().is(expected))
                    .andExpect(jsonPath("$.code").exists()).andReturn().getResponse().getContentAsString();
            assertFalse(response.contains("sensitive detail"));
        }
        limited.perform(request(body("1"))).andExpect(status().isOk());
    }
}
