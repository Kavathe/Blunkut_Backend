package com.blinkut.inventory.api;

import com.blinkut.inventory.service.ReservationService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReservationController {
    private final ReservationService reservations;
    private final ReservationBuyer buyer;
    private final Semaphore capacity;

    public ReservationController(ReservationService reservations, ReservationBuyer buyer,
                                 @Value("${inventory.reserve-max-in-flight:32}") int maxInFlight) {
        if (maxInFlight < 1) throw new IllegalArgumentException("Reservation capacity must be positive");
        this.reservations = reservations;
        this.buyer = buyer;
        this.capacity = new Semaphore(maxInFlight);
    }

    @PostMapping(path = "/api/cart/reserve", consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ReserveResponse reserve(@Valid @RequestBody ReserveRequest body, HttpServletRequest request) {
        String userId = buyer.require(request);
        String key = requestKey(request);
        // Reject overload before opening a transaction or waiting for a database connection.
        if (!capacity.tryAcquire()) throw new Busy();
        try {
            return new ReserveResponse(reservations.reserve(body.inventoryId(), userId, body.qty(), key));
        } finally {
            capacity.release();
        }
    }

    @PostMapping(path = "/api/cart/reserve/nearest", consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public NearestReserveResponse nearest(@Valid @RequestBody NearestReserveRequest body, HttpServletRequest request) {
        String userId = buyer.require(request);
        String key = requestKey(request);
        if (!capacity.tryAcquire()) throw new Busy();
        try {
            var hold = reservations.reserveNearest(body.productId(), body.location(), userId, body.qty(), key);
            return new NearestReserveResponse(hold.reservationId(), hold.storeId());
        } finally {
            capacity.release();
        }
    }

    private static String requestKey(HttpServletRequest request) {
        var keys = request.getHeaders("Idempotency-Key");
        if (!keys.hasMoreElements()) return null;
        String key = keys.nextElement();
        if (keys.hasMoreElements() || key.isBlank() || key.length() > 128) throw new InvalidKey();
        return key;
    }

    static class InvalidKey extends RuntimeException {}
    static class Busy extends RuntimeException {}
}
