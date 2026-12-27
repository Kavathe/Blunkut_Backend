package com.blinkut.inventory.api;

import com.blinkut.inventory.entity.InventoryId;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

public record ReserveRequest(
        @JsonProperty("store_id") @JsonDeserialize(using = Identifier.class)
        @NotBlank @Size(max = 64)
        @Pattern(regexp = "[^\\x00]*", message = "Must not contain a null character.") String storeId,
        @JsonProperty("product_id") @JsonDeserialize(using = Identifier.class)
        @NotBlank @Size(max = 64)
        @Pattern(regexp = "[^\\x00]*", message = "Must not contain a null character.") String productId,
        @NotNull @Positive Integer qty) {

    InventoryId inventoryId() {
        return new InventoryId(storeId, productId);
    }

    // Avoid coercing 123 and true into the real inventory keys "123" and "true".
    public static final class Identifier extends ValueDeserializer<String> {
        @Override
        public String deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_STRING)) {
                return context.reportInputMismatch(String.class, "Inventory IDs must be strings.");
            }
            return parser.getString();
        }
    }
}
