package com.blinkut.inventory.service;

import com.blinkut.inventory.entity.GeoPoint;
import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.repository.StoreLocationRepository;
import com.blinkut.inventory.repository.InventoryRepository;
import com.blinkut.inventory.security.SecurityConfig;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "inventory.eval.enabled", havingValue = "true")
public class EvaluationService {
    private final InventoryRepository inventory;
    private final JwtEncoder encoder;
    private final StoreLocationRepository locations;
    private final TransactionTemplate transaction;

    public EvaluationService(InventoryRepository inventory, JwtEncoder encoder,
                             StoreLocationRepository locations, TransactionTemplate transaction) {
        this.locations = locations;
        this.transaction = transaction;
        this.inventory = inventory;
        this.encoder = encoder;
    }

    public record User(String id, String token) {
        @Override public String toString() { return "User[id=" + id + "]"; }
    }

    public List<User> setup(InventoryId id, int stock, int count, GeoPoint location) {
        // Finish signing before taking any database lock. Tokens are returned only after commit.
        var users = new ArrayList<User>(count);
        Instant now = Instant.now();
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        for (int i = 0; i < count; i++) {
            String userId = UUID.randomUUID().toString();
            var claims = JwtClaimsSet.builder()
                    .issuer(SecurityConfig.EVAL_ISSUER).audience(List.of(SecurityConfig.AUDIENCE, "blinkut-catalog",
                            "blinkut-checkout", "blinkut-notifications"))
                    .subject(userId).issuedAt(now).expiresAt(now.plus(Duration.ofHours(1)))
                    .claim("scope", SecurityConfig.RESERVE_SCOPE + " catalog:read checkout:order notifications:read").build();
            String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
            users.add(new User(userId, token));
        }
        // Seed coordinates, stock and the stock event in one commit, after signing all tokens.
        transaction.executeWithoutResult(tx -> {
            int written = inventory.seedForEvaluation(id.storeId(), id.productId(), stock, UUID.randomUUID());
            if (written == 0) throw new ActiveReservations();
            if (location != null) locations.upsert(id.storeId(), location.latitude(), location.longitude());
        });
        return users;
    }

    public static class ActiveReservations extends RuntimeException {}
}
