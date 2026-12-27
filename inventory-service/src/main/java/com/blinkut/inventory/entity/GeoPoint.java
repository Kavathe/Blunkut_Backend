package com.blinkut.inventory.entity;

import jakarta.persistence.Embeddable;

/** Signed decimal degrees. A store and a delivery address use the same coordinate system. */
@Embeddable
public record GeoPoint(Double latitude, Double longitude) {
    public GeoPoint {
        if (latitude == null || longitude == null || !Double.isFinite(latitude) || !Double.isFinite(longitude)
                || Math.abs(latitude) > 90 || Math.abs(longitude) > 180) {
            throw new IllegalArgumentException("Expected latitude in [-90,90] and longitude in [-180,180]");
        }
        // Normalize equivalent points for distance ranking and request retries.
        if (latitude == 0) latitude = 0.0;
        if (longitude == 0 || Math.abs(latitude) == 90) longitude = 0.0;
        if (longitude == -180) longitude = 180.0;
    }
}
