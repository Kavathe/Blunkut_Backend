package com.blinkut.inventory.api;

import com.blinkut.inventory.entity.GeoPoint;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.annotation.JsonDeserialize;

public record NearestReserveRequest(
        @JsonProperty("product_id") @JsonDeserialize(using = ReserveRequest.Identifier.class)
        @NotBlank @Size(max = 64)
        @Pattern(regexp = "[^\\x00]*", message = "Must not contain a null character.") String productId,
        @NotNull @Positive Integer qty,
        @NotNull GeoPoint location) {}
