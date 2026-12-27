package com.blinkut.inventory.api;

import com.blinkut.inventory.entity.GeoPoint;
import com.blinkut.inventory.entity.InventoryId;
import com.blinkut.inventory.service.EvaluationService;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.annotation.JsonDeserialize;

@RestController
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "inventory.eval.enabled", havingValue = "true")
public class EvaluationController {
    private final EvaluationService evaluation;

    public EvaluationController(EvaluationService evaluation) {
        this.evaluation = evaluation;
    }

    public record SetupRequest(
            @JsonProperty("store_id") @JsonDeserialize(using = ReserveRequest.Identifier.class)
            @NotBlank @Size(max = 64) @Pattern(regexp = "[^\\x00]*") String storeId,
            @JsonProperty("product_id") @JsonDeserialize(using = ReserveRequest.Identifier.class)
            @NotBlank @Size(max = 64) @Pattern(regexp = "[^\\x00]*") String productId,
            @NotNull @PositiveOrZero Integer stock,
            @NotNull @Positive @Max(50000) Integer users, GeoPoint location) {}

    public record SetupResponse(List<EvaluationService.User> users) {}

    @PostMapping(path = "/api/eval/setup", consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<SetupResponse> setup(@Valid @RequestBody SetupRequest body) {
        var id = new InventoryId(body.storeId(), body.productId());
        var users = evaluation.setup(id, body.stock(), body.users(), body.location());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new SetupResponse(users));
    }
}
