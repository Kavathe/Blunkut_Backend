package com.blinkut.inventory.api;

import com.blinkut.inventory.entity.Reservation;
import com.blinkut.inventory.service.ReservationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/internal/reservations/{id}")
public class SettlementController {
    public record Owner(@NotBlank @Size(max = 128) String buyer) {}
    public record Result(Reservation.Status status) {}

    private final ReservationService reservations;

    public SettlementController(ReservationService reservations) {
        this.reservations = reservations;
    }

    @PostMapping("/check")
    Result check(@PathVariable UUID id, @Valid @RequestBody Owner owner) {
        return new Result(reservations.check(id, owner.buyer()));
    }

    @PostMapping("/confirm")
    Result confirm(@PathVariable UUID id, @Valid @RequestBody Owner owner) {
        return new Result(reservations.confirm(id, owner.buyer()));
    }

    @PostMapping("/release")
    Result release(@PathVariable UUID id, @Valid @RequestBody Owner owner) {
        return new Result(reservations.release(id, owner.buyer()));
    }
}
