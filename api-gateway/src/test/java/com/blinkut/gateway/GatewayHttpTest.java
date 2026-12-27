package com.blinkut.gateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "gateway.jwt-key=" + GatewayHttpTest.KEY, "gateway.eval-enabled=false",
        "gateway.flash-products=HOT", "gateway.flash-rate=1", "gateway.flash-burst=1",
        "gateway.routes.reserve.max-in-flight=1", "gateway.routes.reserve.timeout-ms=2000",
        "gateway.routes.restock.rate=1", "gateway.routes.restock.burst=1",
        "gateway.routes.checkout.burst=1", "gateway.routes.checkout.rate=1",
        "METRICS_SCRAPE_KEY=0123456789abcdef0123456789abcdef",
        "spring.data.redis.timeout=2s"
})
class GatewayHttpTest {
    static final String KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";
    private static final String RESERVE = "/api/cart/reserve";
    private static final HttpServer origin;
    private static final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private static final AtomicInteger calls = new AtomicInteger();
    private static volatile CountDownLatch blocked, resume;
    private static volatile Captured last;
    record Captured(String path, String bearer, String key, String signature, String internal, String correlation, byte[] body) {}

    static {
        try {
            origin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
            origin.createContext("/", GatewayHttpTest::handle);
            origin.setExecutor(pool);
            origin.start();
        } catch (IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    @DynamicPropertySource
    static void upstream(DynamicPropertyRegistry registry) {
        for (var route : GatewaySettings.Route.values()) {
            registry.add("gateway.routes." + route.name().toLowerCase(Locale.ROOT) + ".upstream",
                    () -> "http://127.0.0.1:" + origin.getAddress().getPort());
        }
    }

    private static void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            calls.incrementAndGet();
            var headers = exchange.getRequestHeaders();
            byte[] body = exchange.getRequestBody().readAllBytes();
            last = new Captured(exchange.getRequestURI().toString(), headers.getFirst("Authorization"),
                    headers.getFirst("Idempotency-Key"), headers.getFirst("X-Signature"),
                    headers.getFirst("X-Checkout-Key"), headers.getFirst(RequestTelemetry.HEADER), body);
            String text = new String(body, StandardCharsets.UTF_8);
            if (text.contains("SLOW")) {
                blocked.countDown();
                try { resume.await(8, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            int code = text.contains("SOLD") ? 409 : text.contains("BUSY") ? 429 : 200;
            if (code == 429) exchange.getResponseHeaders().add("Retry-After", "3");
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("Cache-Control", "no-store");
            byte[] response = (code == 409 ? "{\"code\":\"SOLD_OUT\"}" : "{\"ok\":true}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, response.length);
            exchange.getResponseBody().write(response);
        }
    }

    @AfterAll
    static void shutdown() {
        origin.stop(0);
        pool.shutdownNow();
    }

    @Autowired WebApplicationContext context;
    private MockMvc mvc;
    private final String store = UUID.randomUUID().toString();
    private final String buyer = token("blinkut-inventory", "inventory:reserve");

    @BeforeEach
    void setup() {
        calls.set(0);
        last = null;
        blocked = new CountDownLatch(1);
        resume = new CountDownLatch(1);
        mvc = MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean(RequestTelemetry.class)).apply(springSecurity()).build();
    }

    @Test
    void propagatesOnlySafeIdsAndRestoresThreadContext() throws Exception {
        try (var ignored = org.slf4j.MDC.putCloseable(RequestTelemetry.ID, "outer")) {
            mvc.perform(reserve("P", buyer).header(RequestTelemetry.HEADER, "demo-42"))
                    .andExpect(status().isOk()).andExpect(header().string(RequestTelemetry.HEADER, "demo-42"));
            assertEquals("demo-42", last.correlation());
            assertEquals("outer", org.slf4j.MDC.get(RequestTelemetry.ID));
            var response = mvc.perform(reserve("P", buyer).header(RequestTelemetry.HEADER, "bad id"))
                    .andExpect(status().isOk()).andReturn().getResponse();
            assertEquals(last.correlation(), response.getHeader(RequestTelemetry.HEADER));
            UUID.fromString(last.correlation());
            mvc.perform(post("/api/checkout").header(RequestTelemetry.HEADER, "first", "second"))
                    .andExpect(status().isUnauthorized()).andExpect(header().exists(RequestTelemetry.HEADER));
            assertEquals("outer", org.slf4j.MDC.get(RequestTelemetry.ID));
        }
    }

    @Test
    void buyerCannotScrapeMetrics() throws Exception {
        mvc.perform(get("/actuator/prometheus")).andExpect(status().isUnauthorized());
        mvc.perform(get("/actuator/prometheus").header("Authorization", buyer)).andExpect(status().isForbidden());
        mvc.perform(get("/actuator/prometheus").header("X-Metrics-Key", "incorrect"))
                .andExpect(status().isUnauthorized());
    }

    private static String token(String audience, String scope) {
        var encoder = NimbusJwtEncoder.withSecretKey(new SecretKeySpec(Base64.getDecoder().decode(KEY), "HmacSHA256"))
                .algorithm(MacAlgorithm.HS256).build();
        var claims = JwtClaimsSet.builder().issuer("blinkut").audience(List.of(audience))
                .subject(UUID.randomUUID().toString()).expiresAt(Instant.now().plusSeconds(120))
                .claim("scope", scope).build();
        return "Bearer " + encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }

    private MockHttpServletRequestBuilder reserve(String product, String token) {
        return post(RESERVE).contentType(MediaType.APPLICATION_JSON).header("Authorization", token)
                .content("{\"store_id\":\"" + store + "\",\"product_id\":\"" + product + "\",\"qty\":1}");
    }

    @Test
    void shedExcessReservationsButServeCatalogDuringAStalledWrite() throws Exception {
        var slow = pool.submit(() -> mvc.perform(reserve("SLOW", buyer)).andReturn().getResponse().getStatus());
        try {
            assertTrue(blocked.await(4, TimeUnit.SECONDS));
            mvc.perform(reserve("SECOND", buyer)).andExpect(status().isTooManyRequests())
                    .andExpect(header().string("Retry-After", "1")).andExpect(jsonPath("$.code").value("OVERLOADED"));
            mvc.perform(get("/api/stores/S1/products")
                    .header("Authorization", token("blinkut-catalog","catalog:read")))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.ok").value(true));
            assertFalse(slow.isDone());
        } finally {
            resume.countDown();
        }
        assertEquals(200, slow.get(4, TimeUnit.SECONDS));
        mvc.perform(reserve("NEXT", buyer)).andExpect(status().isOk());
    }

    @Test
    void timeoutReleasesCapacityAndDoesNotRetryThePost() throws Exception {
        try {
            mvc.perform(reserve("SLOW", buyer)).andExpect(status().isGatewayTimeout())
                    .andExpect(jsonPath("$.code").value("UPSTREAM_TIMEOUT"));
            assertEquals(1, calls.get());
            mvc.perform(reserve("NEXT", buyer)).andExpect(status().isOk());
        } finally {
            resume.countDown();
        }
    }

    @Test
    void queuedRequestsDoNotReachInventoryUntilAdmitted() throws Exception {
        mvc.perform(reserve("HOT", buyer)).andExpect(status().isOk());
        String waiting = token("blinkut-inventory", "inventory:reserve");
        mvc.perform(reserve("HOT", waiting)).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1")).andExpect(jsonPath("$.position").value(1))
                .andExpect(jsonPath("$.code").value("WAITING_ROOM"));
        assertEquals(1, calls.get());
        Thread.sleep(1100);
        mvc.perform(reserve("HOT", waiting)).andExpect(status().isOk());
        assertEquals(2, calls.get());
    }

    @Test
    void forwardsAuthenticatedKeyAndGenuineStockAndOverloadReplies() throws Exception {
        mvc.perform(reserve("SOLD", buyer).header("Idempotency-Key","same")
                .header("X-Checkout-Key","should-never-arrive"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("SOLD_OUT"));
        assertEquals(RESERVE, last.path());
        assertEquals(buyer, last.bearer());
        assertEquals("same", last.key());
        assertNull(last.internal());
        mvc.perform(reserve("BUSY", buyer)).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "3"));
    }

    @Test
    void nearestUsesOneFlashQueueRegardlessOfDeliveryCoordinates() throws Exception {
        String body = """
                {"product_id":"HOT","qty":1,"location":{"latitude":18.5,"longitude":73.8}}
                """;
        mvc.perform(post(GatewayController.NEAREST).contentType("application/json").header("Authorization", buyer)
                .header("Idempotency-Key","first-key").content(body))
                .andExpect(status().isOk());
        assertEquals(GatewayController.NEAREST, last.path());
        assertEquals("first-key", last.key());
        assertEquals(buyer, last.bearer());
        assertArrayEquals(body.getBytes(StandardCharsets.UTF_8), last.body());
        mvc.perform(post(GatewayController.NEAREST).contentType("application/json")
                .header("Authorization", token("blinkut-inventory", "inventory:reserve"))
                .content(body.replace("18.5","19.4"))).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After","1")).andExpect(jsonPath("$.code").value("WAITING_ROOM"));
        assertEquals(1, calls.get());
    }

    @Test
    void nearestRejectsInvalidLocationAndWrongCredentialsBeforeForwarding() throws Exception {
        String path = GatewayController.NEAREST;
        mvc.perform(post(path).contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
        mvc.perform(post(path).contentType("application/json").content("{}")
                .header("Authorization", token("blinkut-inventory", "catalog:read"))).andExpect(status().isForbidden());
        String body = """
                {"product_id":"P","qty":1,"location":{"latitude":91,"longitude":73}}
                """;
        mvc.perform(post(path).contentType("application/json").header("Authorization", buyer)
                .content(body)).andExpect(status().isBadRequest());
        mvc.perform(post(path).contentType("application/json").header("Authorization", buyer)
                .content(body.replace("91", "true"))).andExpect(status().isBadRequest());
        assertEquals(0, calls.get());
    }

    @Test
    void restockRequiresAnOperatorWithTheCatalogAudience() throws Exception {
        String path = "/api/stores/S1/restock-suggestions";
        mvc.perform(get(path)).andExpect(status().isUnauthorized());
        mvc.perform(get(path).header("Authorization", token("blinkut-catalog", "catalog:read")))
                .andExpect(status().isForbidden());
        mvc.perform(get(path).header("Authorization", token("blinkut-inventory", "restock:read")))
                .andExpect(status().isForbidden());
        assertEquals(0, calls.get());
    }

    @Test
    void operatorLimitsAreIndependentFromCatalogBrowsing() throws Exception {
        String path = "/api/stores/S1/restock-suggestions";
        String operator = token("blinkut-catalog", "restock:read catalog:read");
        mvc.perform(get(path).header("Authorization", operator)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));
        assertEquals(path, last.path());
        assertEquals(operator, last.bearer());
        mvc.perform(get(path).header("Authorization", operator)).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1")).andExpect(jsonPath("$.code").value("RATE_LIMITED"));
        mvc.perform(get("/api/stores/S1/products").header("Authorization", operator)).andExpect(status().isOk());
        assertEquals(2, calls.get());
    }

    @Test
    void checkoutAndPollingHaveSeparateLimits() throws Exception {
        String token = token("blinkut-checkout", "checkout:order");
        UUID id = UUID.randomUUID();
        String order = "{\"reservation_id\":\"" + id + "\"}";
        mvc.perform(post("/api/checkout").contentType("application/json").header("Authorization", token)
                .content(order)).andExpect(status().isBadRequest());
        var checkout = post("/api/checkout").header("Authorization", token).header("Idempotency-Key","purchase")
                .contentType("application/json").content(order);
        mvc.perform(checkout).andExpect(status().isOk());
        assertEquals("purchase", last.key());
        mvc.perform(checkout).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("RATE_LIMITED"))
                .andExpect(header().string("Retry-After", "1"));
        mvc.perform(get("/api/orders/" + id).header("Authorization", token)).andExpect(status().isOk());
        assertEquals("/api/orders/" + id, last.path());
    }

    @Test
    void webhookSignatureCoversTheOriginalBytes() throws Exception {
        byte[] raw = "{  \"value\" : \"₹\" }\n".getBytes(StandardCharsets.UTF_8);
        mvc.perform(post("/api/payments/webhook").header("X-Signature", "t=123,v1=abc")
                .contentType("application/json").content(raw)).andExpect(status().isOk());
        assertArrayEquals(raw, last.body());
        assertEquals("t=123,v1=abc", last.signature());
        assertNull(last.bearer());
        mvc.perform(get("/api/notifications?limit=4&before=8")
                .header("Authorization", token("blinkut-notifications", "notifications:read")))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"));
        assertEquals("/api/notifications?limit=4&before=8", last.path());
    }

    @Test
    void refusesInvalidRequestsAndPrivateEndpointsBeforeForwarding() throws Exception {
        mvc.perform(post(RESERVE).contentType("application/json").content("{}")).andExpect(status().isUnauthorized());
        mvc.perform(reserve("HOT", token("blinkut-catalog", "inventory:reserve"))).andExpect(status().isForbidden());
        mvc.perform(reserve("HOT", token("blinkut-inventory", "catalog:read"))).andExpect(status().isForbidden());
        mvc.perform(post("/internal/reservations/id/confirm").header("Authorization", buyer))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/eval/setup").contentType("application/json").content("{}")).andExpect(status().isNotFound());
        mvc.perform(reserve("HOT", buyer).content("x".repeat(8200))).andExpect(status().is(413));
        mvc.perform(reserve("HOT", buyer).header("Idempotency-Key", "a", "b")).andExpect(status().isBadRequest());
        mvc.perform(reserve("HOT", buyer).content("""
                {"store_id":"S","product_id":"P","product_id":"HOT","qty":1}
                """)).andExpect(status().isBadRequest());
        assertEquals(0, calls.get());
    }
}
