package com.blinkut.checkout;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import org.slf4j.MDC;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
public class InventoryClient {
    public enum State { ACTIVE, CONFIRMED, RELEASED, EXPIRED }
    public enum Command { CHECK, CONFIRM, RELEASE }
    record Reply(State status) {}

    private final HttpClient http;
    private final ObjectMapper json;
    private final String base;
    private final String key;

    public InventoryClient(HttpClient http, ObjectMapper json, @Value("${checkout.inventory-url}") String base,
                           @Value("${checkout.inventory-key}") String key) {
        if (key.isBlank() || key.length() < 32) throw new IllegalStateException("Set INVENTORY_CHECKOUT_KEY");
        this.http = http;
        this.json = json;
        this.base = base;
        this.key = key;
    }

    public State send(Command command, UUID reservationId, String buyer) {
        URI uri = URI.create(base + "/internal/reservations/" + reservationId + "/"
                + command.name().toLowerCase(java.util.Locale.ROOT));
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2))
                .header(RequestTelemetry.HEADER, RequestTelemetry.currentId())
                .header("Content-Type", "application/json").header("X-Checkout-Key", key)
                .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(Map.of("buyer", buyer))))
                .build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() == 404 && command == Command.CHECK) {
                MDC.put("reason", "RESERVATION_NOT_FOUND");
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Reservation not found");
            }
            if (response.statusCode() == 200) {
                Reply reply = json.readValue(response.body(), Reply.class);
                if (reply != null && reply.status() != null) return reply.status();
            }
            MDC.put("reason", switch (response.statusCode()) {
                case 401, 403 -> "INVENTORY_AUTH";
                case 429 -> "INVENTORY_OVERLOADED";
                case 200 -> "INVENTORY_INVALID_REPLY";
                default -> "INVENTORY_HTTP_ERROR";
            });
        } catch (InterruptedException interrupted) {
            MDC.put("reason", "INVENTORY_INTERRUPTED");
            Thread.currentThread().interrupt();
        } catch (HttpTimeoutException timeout) {
            MDC.put("reason", "INVENTORY_TIMEOUT");
        } catch (IOException failure) {
            MDC.put("reason", "INVENTORY_IO");
        } catch (JacksonException invalid) {
            MDC.put("reason", "INVENTORY_INVALID_REPLY");
        }
        // Any ambiguous result is retryable, never proof that a hold expired.
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Inventory unavailable");
    }
}
