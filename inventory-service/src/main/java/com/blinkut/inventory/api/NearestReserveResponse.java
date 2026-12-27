package com.blinkut.inventory.api;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

public record NearestReserveResponse(@JsonProperty("reservation_id") UUID reservationId,
                                     @JsonProperty("store_id") String storeId) {}
