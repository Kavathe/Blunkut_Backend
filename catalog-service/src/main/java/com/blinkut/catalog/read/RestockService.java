package com.blinkut.catalog.read;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** A read-only rolling forecast. Calling this method cannot reserve or replenish stock. */
@Service
public class RestockService {
    public record Report(@JsonProperty("store_id") String storeId,
                         @JsonProperty("as_of") String asOf,
                         @JsonProperty("window_minutes") int windowMinutes,
                         @JsonProperty("cover_minutes") int coverMinutes,
                         List<Suggestion> products) {}

    public record Suggestion(@JsonProperty("product_id") String productId,
                             int available,
                             @JsonProperty("inventory_version") long inventoryVersion,
                             @JsonProperty("units_sold") long unitsSold,
                             @JsonProperty("units_per_hour") BigDecimal unitsPerHour,
                             @JsonProperty("target_stock") long targetStock,
                             @JsonProperty("suggested_qty") long suggestedQty) {}

    private final ProductRepository products;
    private final int window;
    private final int cover;

    public RestockService(ProductRepository products,
                          @Value("${catalog.restock.window-minutes}") int window,
                          @Value("${catalog.restock.cover-minutes}") int cover) {
        if (window < 1 || window > 10080 || cover < 1 || cover > 10080) {
            throw new IllegalArgumentException("Restock window and cover must each be 1 to 10080 minutes");
        }
        this.products = products;
        this.window = window;
        this.cover = cover;
    }

    public Report suggest(String store) {
        Instant asOf = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var rows = products.stockAndSales(store, asOf.minus(window, ChronoUnit.MINUTES), asOf);
        var suggestions = rows.stream().map(this::forecast)
                .sorted(Comparator.comparingLong(Suggestion::suggestedQty).reversed()
                        .thenComparing(Suggestion::productId))
                .toList();
        return new Report(store, asOf.toString(), window, cover, suggestions);
    }

    private Suggestion forecast(ProductRepository.StockAndSales row) {
        BigDecimal units = BigDecimal.valueOf(row.getUnitsSold());
        BigDecimal minutes = BigDecimal.valueOf(window);
        BigDecimal hourly = units.multiply(BigDecimal.valueOf(60)).divide(minutes, 4, RoundingMode.HALF_UP);
        // Round up once using the full sales count. The hourly rate is for display only.
        long target = units.multiply(BigDecimal.valueOf(cover)).divide(minutes, 0, RoundingMode.CEILING)
                .longValueExact();
        return new Suggestion(row.getProductId(), row.getAvailable(), row.getInventoryVersion(),
                row.getUnitsSold(), hourly, target, Math.max(0L, target - row.getAvailable()));
    }
}
