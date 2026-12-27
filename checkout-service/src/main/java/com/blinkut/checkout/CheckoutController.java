package com.blinkut.checkout;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@RestController
public class CheckoutController {
    public record Request(@NotNull @JsonProperty("reservation_id") UUID reservationId) {}
    public record OrderView(UUID id, CheckoutOrder.Status status) {
        static OrderView of(CheckoutOrder order) {
            return new OrderView(order.id(), order.status());
        }
    }

    private final CheckoutSaga saga;
    private final CheckoutStore store;
    private final WebhookSignature signature;
    private final ObjectMapper json;

    public CheckoutController(CheckoutSaga saga, CheckoutStore store, WebhookSignature signature, ObjectMapper json) {
        this.saga = saga;
        this.store = store;
        this.signature = signature;
        this.json = json;
    }

    @PostMapping(value = "/api/checkout", consumes = "application/json")
    OrderView checkout(@AuthenticationPrincipal Jwt jwt, @RequestHeader HttpHeaders headers,
                       @Valid @RequestBody Request request) {
        var keys = headers.get("Idempotency-Key");
        if (keys == null || keys.size() != 1 || keys.getFirst().isBlank()
                || keys.getFirst().length() > 128 || keys.getFirst().indexOf(0) >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Supply one Idempotency-Key");
        }
        return OrderView.of(saga.checkout(jwt.getSubject(), keys.getFirst(), request.reservationId()));
    }

    @GetMapping("/api/orders/{id}")
    OrderView read(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return OrderView.of(store.read(id, jwt.getSubject()));
    }

    @PostMapping(value = "/api/payments/webhook", consumes = "application/json")
    @ResponseStatus(HttpStatus.OK)
    void webhook(@RequestHeader HttpHeaders headers, @RequestBody byte[] body) {
        var values = headers.get("X-Signature");
        if (values == null || values.size() != 1 || !signature.valid(values.getFirst(), body)) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid webhook signature");
        }
        PaymentEvent event;
        try {
            event = json.readValue(body, PaymentEvent.class);
            if (event == null) throw new IllegalArgumentException();
        } catch (JacksonException | IllegalArgumentException invalid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid payment event");
        }
        store.accept(event);
    }
}
