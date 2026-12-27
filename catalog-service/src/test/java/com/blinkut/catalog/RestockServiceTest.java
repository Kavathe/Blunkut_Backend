package com.blinkut.catalog;

import com.blinkut.catalog.read.ProductRepository;
import com.blinkut.catalog.read.ProductRepository.StockAndSales;
import com.blinkut.catalog.read.RestockService;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RestockServiceTest {
    private final ProductRepository repository = mock(ProductRepository.class);

    private StockAndSales row(String product, long sold, int available) {
        var row = mock(StockAndSales.class);
        when(row.getProductId()).thenReturn(product);
        when(row.getUnitsSold()).thenReturn(sold);
        when(row.getAvailable()).thenReturn(available);
        return row;
    }

    @Test
    void roundsUpDemandWithConfigurableWindowAndCoverage() {
        var row = row("P", 5, 2);
        when(repository.stockAndSales(eq("S"), any(), any())).thenAnswer(call -> {
            assertEquals(Duration.ofMinutes(90), Duration.between(call.getArgument(1), call.getArgument(2)));
            return List.of(row);
        });
        var product = new RestockService(repository, 90, 120).suggest("S").products().getFirst();
        assertEquals(new BigDecimal("3.3333"), product.unitsPerHour());
        assertEquals(7, product.targetStock());
        assertEquals(5, product.suggestedQty());
    }

    @Test
    void displayRateRoundingCannotTurnOneUnitIntoTwo() {
        var row = row("P", 1, 0);
        when(repository.stockAndSales(any(), any(), any())).thenReturn(List.of(row));
        var product = new RestockService(repository, 9, 9).suggest("S").products().getFirst();
        assertEquals(new BigDecimal("6.6667"), product.unitsPerHour());
        assertEquals(1, product.targetStock());
    }

    @Test
    void noNegativeOrdersAndTiesHaveStableProductOrder() {
        var rows = List.of(row("b", 0, 0), row("a", 2, 20), row("c", 3, 1));
        when(repository.stockAndSales(any(), any(), any())).thenReturn(rows);
        var report = new RestockService(repository, 60, 120).suggest("S");
        assertEquals(List.of("c", "a", "b"), report.products().stream().map(p -> p.productId()).toList());
        assertEquals(List.of(5L, 0L, 0L), report.products().stream().map(p -> p.suggestedQty()).toList());
    }

    @Test
    void invalidConfigurationFailsAtStartup() {
        assertThrows(IllegalArgumentException.class, () -> new RestockService(repository, 0, 120));
        assertThrows(IllegalArgumentException.class, () -> new RestockService(repository, 60, -1));
        assertThrows(IllegalArgumentException.class, () -> new RestockService(repository, 10081, 10));
    }
}
