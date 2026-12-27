package com.blinkut.catalog.api;

import com.blinkut.catalog.read.CatalogCache;
import com.blinkut.catalog.read.RestockService;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.*;

@RestController
public class CatalogController {
    private final CatalogCache catalog;
    private final RestockService restock;

    public CatalogController(CatalogCache catalog, RestockService restock) {
        this.catalog = catalog;
        this.restock = restock;
    }

    @GetMapping(value = "/api/stores/{storeId}/products", produces = "application/json")
    public ResponseEntity<?> products(@PathVariable String storeId) {
        if (invalid(storeId)) {
            return ResponseEntity.badRequest().body(Map.of("code", "INVALID_STORE"));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(catalog.products(storeId));
    }

    @GetMapping(value = "/api/stores/{storeId}/restock-suggestions", produces = "application/json")
    public ResponseEntity<?> suggestions(@PathVariable String storeId) {
        if (invalid(storeId)) {
            return ResponseEntity.badRequest().body(Map.of("code", "INVALID_STORE"));
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(restock.suggest(storeId));
    }

    private static boolean invalid(String storeId) {
        return storeId.isBlank() || storeId.length() > 64 || storeId.indexOf(0) >= 0;
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
    ResponseEntity<?> unavailable() {
        return ResponseEntity.status(503).body(Map.of("code", "CATALOG_UNAVAILABLE"));
    }
}
