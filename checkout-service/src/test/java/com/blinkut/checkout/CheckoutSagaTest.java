package com.blinkut.checkout;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import static com.blinkut.checkout.CheckoutOrder.Status.*;
import static com.blinkut.checkout.InventoryClient.Command.*;
import static com.blinkut.checkout.PaymentEvent.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "checkout.jwt-secret-base64=AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
        "checkout.webhook-secret=test-webhook-key",
        "checkout.worker-enabled=false", "checkout.outbox.enabled=false", "checkout.mock-delay=0s",
        "spring.flyway.schemas=checkout_test",
        "spring.flyway.default-schema=checkout_test",
        "spring.jpa.properties.hibernate.default_schema=checkout_test"
})
class CheckoutSagaTest {
    @Autowired CheckoutStore store;
    @Autowired CheckoutSaga saga;
    @Autowired WebApplicationContext context;
    @Autowired ObjectMapper json;
    @Autowired WebhookSignature signer;
    @Autowired JdbcTemplate sql;
    @MockitoBean InventoryClient inventory;

    private MockMvc mvc;
    private final UUID hold = UUID.randomUUID();
    private final String buyer = "buyer";
    private final String key = "attempt-42";

    @BeforeEach
    void setup() {
        sql.execute("truncate table checkout_test.order_outbox, checkout_test.payment_event, "
                + "checkout_test.mock_payment, checkout_test.checkout_order");
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        when(inventory.send(CHECK, hold, buyer)).thenReturn(InventoryClient.State.ACTIVE);
    }

    private UUID start() {
        return saga.checkout(buyer, key, hold).id();
    }

    private CheckoutOrder.Status state(UUID id) {
        return store.read(id, buyer).status();
    }

    private void due(UUID id) {
        sql.update("update checkout_test.checkout_order set next_attempt_at = now() - interval '1 second' where id=?", id);
    }

    private void deadline(UUID id) {
        sql.update("update checkout_test.checkout_order set payment_deadline = now() - interval '1 second' where id=?", id);
        due(id);
    }

    private void receive(UUID id, PaymentEvent.Outcome outcome) {
        store.accept(new PaymentEvent(UUID.randomUUID(), id, outcome));
    }

    private CheckoutStore.Work work() {
        var batch = store.claimWork();
        assertEquals(1, batch.size());
        return batch.getFirst();
    }

    @Test
    void simultaneousRetriesCreateOneOrderAndOnePayment() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(12)) {
            List<Future<UUID>> futures = IntStream.range(0, 24).mapToObj(i ->
                    pool.submit(() -> { start.await(); return start(); })).toList();
            start.countDown();
            UUID id = futures.getFirst().get(15, TimeUnit.SECONDS);
            for (var result : futures) assertEquals(id, result.get(15, TimeUnit.SECONDS));
            assertEquals(PENDING_PAYMENT, state(id));
            assertEquals(1, store.claimCallbacks().size());
            assertTrue(store.claimCallbacks().isEmpty());
        }
    }

    @Test
    void keyAndReservationAreBothUniqueAndResubmissionNeedsNoNetwork() {
        UUID id = start();
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> saga.checkout(buyer, key, UUID.randomUUID())).getStatusCode());
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> saga.checkout(buyer, "other-key", hold)).getStatusCode());
        clearInvocations(inventory);
        assertEquals(id, start());
        verifyNoInteractions(inventory);
    }

    @Test
    void inactiveReservationCannotStartAPayment() {
        when(inventory.send(CHECK, hold, buyer)).thenReturn(InventoryClient.State.EXPIRED);
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class, this::start).getStatusCode());
        assertTrue(store.claimCallbacks().isEmpty());
    }

    @Test
    void replayOfSignedPaymentIsSafeAndConflictingEventIdIsRejected() {
        UUID id = start();
        var event = store.claimCallbacks().getFirst().event();
        store.accept(event);
        store.accept(event);
        assertEquals(CONFIRMING, state(id));
        assertEquals(HttpStatus.CONFLICT, assertThrows(ResponseStatusException.class,
                () -> store.accept(new PaymentEvent(event.eventId(), id, FAILED))).getStatusCode());
        assertEquals(1, sql.queryForObject("select count(*) from checkout_test.payment_event", Integer.class));
    }

    @Test
    void paymentSucceededButConfirmationResponseWasLost() {
        UUID id = start();
        receive(id, SUCCESS);
        when(inventory.send(CONFIRM, hold, buyer))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE))
                .thenReturn(InventoryClient.State.CONFIRMED);
        var first = work();
        assertThrows(ResponseStatusException.class, () -> saga.advance(first));
        assertEquals(CONFIRMING, state(id));
        assertTrue(store.claimWork().isEmpty());
        deadline(id); // A payment that was already accepted must stay on the confirm path.
        saga.advance(work());
        assertEquals(CONFIRMED, state(id));
        receive(id, FAILED);
        assertEquals(CONFIRMED, state(id));
        assertTrue(store.claimWork().isEmpty());
        verify(inventory, never()).send(RELEASE, hold, buyer);
    }

    @Test
    void paidButExpiredRefundsOnce() {
        UUID id = start();
        receive(id, SUCCESS);
        when(inventory.send(CONFIRM, hold, buyer)).thenReturn(InventoryClient.State.EXPIRED);
        saga.advance(work());
        assertEquals(REFUND_PENDING, state(id));
        var refund = work();
        saga.advance(refund);
        saga.advance(refund);
        receive(id, SUCCESS);
        assertEquals(REFUNDED, state(id));
        assertEquals(1, sql.queryForObject("""
                select count(*) from checkout_test.mock_payment where refunded_at is not null
                """, Integer.class));
        assertTrue(store.claimWork().isEmpty());
    }

    @Test
    void failedPaymentReleasesAndLateSuccessIsRefunded() {
        UUID id = start();
        receive(id, FAILED);
        when(inventory.send(RELEASE, hold, buyer)).thenReturn(InventoryClient.State.RELEASED);
        saga.advance(work());
        assertEquals(CANCELLED, state(id));
        receive(id, SUCCESS);
        saga.advance(work());
        assertEquals(REFUNDED, state(id));
        verify(inventory, never()).send(CONFIRM, hold, buyer);
    }

    @Test
    void timeoutRacingSuccessCannotSwitchToConfirmation() {
        UUID id = start();
        deadline(id);
        var previouslyClaimed = work();
        assertEquals(RELEASING, state(id));
        receive(id, SUCCESS);
        store.settle(previouslyClaimed, InventoryClient.State.RELEASED);
        assertEquals(RELEASING_PAID, state(id));
        store.settle(work(), InventoryClient.State.RELEASED);
        saga.advance(work());
        assertEquals(REFUNDED, state(id));
        verify(inventory, never()).send(CONFIRM, hold, buyer);
    }

    @Test
    void successAfterDeadlineBeforeWorkerRunsStillCompensates() {
        UUID id = start();
        deadline(id);
        receive(id, SUCCESS);
        assertEquals(RELEASING_PAID, state(id));
        store.settle(work(), InventoryClient.State.EXPIRED);
        assertEquals(REFUND_PENDING, state(id));
    }

    @Test
    void delayedCallbackAndLeasedWorkRetainTheOriginalRequestId() {
        UUID id;
        try (var ignored = org.slf4j.MDC.putCloseable(RequestTelemetry.ID, "original-request")) {
            id = start();
        }
        var callback = store.claimCallbacks().getFirst();
        assertEquals("original-request", callback.correlationId());
        assertEquals(id, callback.event().orderId());
        store.accept(callback.event());
        assertEquals("original-request", work().correlationId());
    }

    @Test
    void abandonedLeasesAreRecoverableWithSameIdentifiers() {
        UUID id = start();
        var first = store.claimCallbacks().getFirst();
        sql.update("update checkout_test.mock_payment set next_delivery_at = now() where order_id = ?", id);
        assertEquals(first, store.claimCallbacks().getFirst());
        deadline(id);
        var old = work();
        assertTrue(store.claimWork().isEmpty());
        due(id);
        var next = work();
        assertEquals(old, next);
        store.settle(next, InventoryClient.State.RELEASED);
        store.settle(old, InventoryClient.State.RELEASED);
        assertEquals(CANCELLED, state(id));
    }

    @Test
    void checkoutRequiresAuthenticationScopeAndOneKeyAndOrdersArePrivate() throws Exception {
        String body = "{\"reservation_id\":\"" + hold + "\"}";
        var customer = jwt().jwt(token -> token.subject(buyer).claim("scope", "checkout:order"));
        mvc.perform(post("/api/checkout").contentType("application/json").content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/checkout").with(jwt()).contentType("application/json").content(body))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/checkout").with(customer).contentType("application/json").content(body))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/checkout").with(customer).header("Idempotency-Key", key, "second")
                .contentType("application/json").content(body)).andExpect(status().isBadRequest());
        mvc.perform(post("/api/checkout").with(customer).header("Idempotency-Key", key)
                .contentType("application/json").content(body)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING_PAYMENT"));
        UUID id = start();
        mvc.perform(get("/api/orders/" + id).with(customer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id.toString()));
        mvc.perform(get("/api/orders/" + id).with(jwt().jwt(token -> token.subject("other")
                .claim("scope", "checkout:order")))).andExpect(status().isNotFound());
    }

    @Test
    void concurrentWorkersLeaseDisjointBoundedBatches() throws Exception {
        for (int i = 0; i < 25; i++) store.start(buyer, "item-" + i, UUID.randomUUID());
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(store::claimCallbacks);
            var second = threads.submit(store::claimCallbacks);
            var left = first.get(10, TimeUnit.SECONDS);
            var right = second.get(10, TimeUnit.SECONDS);
            assertTrue(left.size() <= CheckoutStore.BATCH_SIZE && right.size() <= CheckoutStore.BATCH_SIZE);
            assertEquals(25, left.size() + right.size());
            assertEquals(25, java.util.stream.Stream.concat(left.stream(), right.stream())
                    .map(callback -> callback.event().orderId()).distinct().count());
        }
    }

    @Test
    void contradictoryInventoryReplyRequiresReview() {
        UUID id = start();
        receive(id, FAILED);
        store.settle(work(), InventoryClient.State.CONFIRMED);
        assertEquals(REVIEW_REQUIRED, state(id));
        assertTrue(store.claimWork().isEmpty());
    }

    @Test
    void webhookChecksTimestampAndExactBytesBeforeParsing() throws Exception {
        UUID id = start();
        long now = Instant.now().getEpochSecond();
        byte[] body = json.writeValueAsBytes(new PaymentEvent(UUID.randomUUID(), id, SUCCESS));
        String header = signer.sign(body, now);
        String url = "/api/payments/webhook";
        for (String invalid : List.of("bad", signer.sign(body, now - 301), signer.sign(body, now + 900))) {
            mvc.perform(post(url).contentType("application/json").header("X-Signature", invalid)
                    .content(body)).andExpect(status().isUnauthorized());
        }
        mvc.perform(post(url).contentType("application/json").header("X-Signature", header)
                .content(" " + new String(body, java.nio.charset.StandardCharsets.UTF_8)))
                .andExpect(status().isUnauthorized());
        byte[] invalidEvent = ("""
                {"order_id":"%s","event_id":"%s","status":0}
                """.formatted(id, UUID.randomUUID())).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        mvc.perform(post(url).contentType("application/json")
                .header("X-Signature", signer.sign(invalidEvent, now)).content(invalidEvent))
                .andExpect(status().isBadRequest());
        assertEquals(PENDING_PAYMENT, state(id));
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(url).contentType("application/json").header("X-Signature", header)
                    .content(body)).andExpect(status().isOk());
        }
        assertEquals(CONFIRMING, state(id));
    }
}
