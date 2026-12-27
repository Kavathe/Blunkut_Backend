package com.blinkut.inventory.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

public record ReserveResponse(@JsonProperty("reservation_id") UUID reservationId) {}
