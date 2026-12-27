package com.blinkut.gateway;

import com.blinkut.gateway.AdmissionControl.Product;
import com.blinkut.gateway.AdmissionControl.Rejection;
import com.blinkut.gateway.GatewaySettings.Route;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static com.blinkut.gateway.GatewaySettings.Route.*;

@RestController
public class GatewayController {
    static final String NEAREST = "/api/cart/reserve/nearest";
    private static final int MAX_BODY = 8192;
    private final GatewaySettings settings;
    private final AdmissionControl admission;
    private final UpstreamClient upstream;
    private final ObjectMapper json;
    private final MeterRegistry meters;
    private final Map<Route, Semaphore> slots = new EnumMap<>(Route.class);

    public GatewayController(GatewaySettings settings, AdmissionControl admission, UpstreamClient upstream,
                             ObjectMapper json, MeterRegistry meters) {
        this.settings = settings;
        this.admission = admission;
        this.upstream = upstream;
        this.json = json;
        this.meters = meters;
        settings.routes().forEach((route, policy) -> slots.put(route, new Semaphore(policy.maxInFlight())));
    }

    @PostMapping(value = "/api/cart/reserve", consumes = "application/json")
    ResponseEntity<?> reserve(@AuthenticationPrincipal Jwt buyer, HttpServletRequest request) throws IOException {
        return dispatch(RESERVE, "/api/cart/reserve", buyer, request);
    }

    @PostMapping(value = NEAREST, consumes = "application/json")
    ResponseEntity<?> nearest(@AuthenticationPrincipal Jwt buyer, HttpServletRequest request) throws IOException {
        return dispatch(RESERVE, NEAREST, buyer, request);
    }

    @PostMapping(value = "/api/checkout", consumes = "application/json")
    ResponseEntity<?> checkout(@AuthenticationPrincipal Jwt buyer, HttpServletRequest request) throws IOException {
        return dispatch(CHECKOUT, "/api/checkout", buyer, request);
    }

    @PostMapping(value = "/api/eval/setup", consumes = "application/json")
    ResponseEntity<?> setup(HttpServletRequest request) throws IOException {
        if (!settings.evalEnabled()) return ResponseEntity.notFound().build();
        return dispatch(SETUP, "/api/eval/setup", null, request);
    }

    @PostMapping(value = "/api/payments/webhook", consumes = "application/json")
    ResponseEntity<?> webhook(HttpServletRequest request) throws IOException {
        return dispatch(WEBHOOK, "/api/payments/webhook", null, request);
    }

    @GetMapping("/api/stores/{store}/products")
    ResponseEntity<?> products(@PathVariable String store, @AuthenticationPrincipal Jwt buyer) throws IOException {
        return dispatch(CATALOG, storePath(store) + "/products", buyer, null);
    }

    @GetMapping("/api/stores/{store}/restock-suggestions")
    ResponseEntity<?> restock(@PathVariable String store, @AuthenticationPrincipal Jwt operator) throws IOException {
        return dispatch(RESTOCK, storePath(store) + "/restock-suggestions", operator, null);
    }

    private static String storePath(String store) {
        if (!identifier(store) || store.equals(".") || store.equals("..")) throw badRequest();
        return "/api/stores/" + UriUtils.encodePathSegment(store, StandardCharsets.UTF_8);
    }

    @GetMapping("/api/orders/{id}")
    ResponseEntity<?> order(@PathVariable UUID id, @AuthenticationPrincipal Jwt buyer) throws IOException {
        return dispatch(ORDER, "/api/orders/" + id, buyer, null);
    }

    @GetMapping("/api/notifications")
    ResponseEntity<?> notifications(@RequestParam(defaultValue = "20") int limit,
                                    @RequestParam(required = false) Long before,
                                    @AuthenticationPrincipal Jwt buyer) throws IOException {
        String query = "?limit=" + limit + (before == null ? "" : "&before=" + before);
        return dispatch(NOTIFICATIONS, "/api/notifications" + query, buyer, null);
    }

    private ResponseEntity<?> dispatch(Route route, String path, Jwt buyer, HttpServletRequest post) throws IOException {
        var capacity = slots.get(route);
        if (!capacity.tryAcquire()) return shed(route, new Rejection("OVERLOADED", null));
        try {
            String key = null;
            String signature = null;
            byte[] body = null;
            if (post != null) {
                if (post.getContentLengthLong() > MAX_BODY) return ResponseEntity.status(413).build();
                body = post.getInputStream().readNBytes(MAX_BODY + 1);
                if (body.length > MAX_BODY) return ResponseEntity.status(413).build();
                if (route == RESERVE || route == CHECKOUT) {
                    key = single(post, "Idempotency-Key");
                    if ((route == CHECKOUT && key == null) ||
                            (key != null && (key.isBlank() || key.length() > 128))) throw badRequest();
                }
                if (route == WEBHOOK) {
                    signature = single(post, "X-Signature");
                    if (signature == null || signature.isBlank()) return ResponseEntity.status(401).build();
                }
            }
            Product item = route == RESERVE ? product(body, NEAREST.equals(path)) : null;
            var rejection = admission.evaluate(route, buyer == null ? null : buyer.getSubject(), item);
            if (rejection != null) return shed(route, rejection);
            return upstream.forward(route, path, body, buyer == null ? null : buyer.getTokenValue(), key, signature);
        } finally {
            capacity.release();
        }
    }

    private ResponseEntity<?> shed(Route route, Rejection rejection) {
        org.slf4j.MDC.put("reason", rejection.code());
        meters.counter("gateway.rejected", "route", route.name(), "reason", rejection.code()).increment();
        return ResponseEntity.status(429).header(HttpHeaders.RETRY_AFTER, "1").body(rejection);
    }

    private String single(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (!values.hasMoreElements()) return null;
        String value = values.nextElement();
        if (values.hasMoreElements()) throw badRequest();
        return value;
    }

    private Product product(byte[] body, boolean nearest) {
        JsonNode node;
        try {
            node = json.readTree(body);
        } catch (JacksonException invalid) {
            throw badRequest();
        }
        if (node == null || !node.isObject() || node.size() != 3) throw badRequest();
        String product = node.path("product_id").stringValue();
        JsonNode qty = node.path("qty");
        if (!identifier(product) || !qty.isIntegralNumber()
                || !qty.canConvertToInt() || qty.intValue() < 1) throw badRequest();
        if (nearest) {
            JsonNode location = node.path("location");
            if (!location.isObject() || location.size() != 2
                    || !coordinate(location.path("latitude"), 90)
                    || !coordinate(location.path("longitude"), 180)) throw badRequest();
            return new Product(null, product);
        }
        String store = node.path("store_id").stringValue();
        if (!identifier(store)) throw badRequest();
        return new Product(store, product);
    }

    private static boolean coordinate(JsonNode value, int bound) {
        return value.isNumber() && Math.abs(value.doubleValue()) <= bound;
    }

    private static boolean identifier(String id) {
        return id != null && !id.isBlank() && id.length() <= 64 && id.indexOf(0) < 0;
    }

    private static ResponseStatusException badRequest() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST);
    }
}
