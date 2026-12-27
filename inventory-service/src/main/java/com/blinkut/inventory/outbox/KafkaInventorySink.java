package com.blinkut.inventory.outbox;

import com.blinkut.inventory.RequestTelemetry;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.producer.ProducerRecord;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.kafka.autoconfigure.DefaultKafkaProducerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "inventory.outbox.enabled", havingValue = "true")
public class KafkaInventorySink {
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper json;
    private final String topic;

    public KafkaInventorySink(KafkaTemplate<String, String> kafka, ObjectMapper json,
                              @Value("${inventory.outbox.topic}") String topic) {
        this.kafka = kafka;
        this.json = json;
        this.topic = topic;
    }

    // Enable local Kafka transactions without replacing the application's JPA transaction manager.
    @Bean
    static DefaultKafkaProducerFactoryCustomizer outboxTransactions() {
        String prefix = "blinkut-inventory-" + UUID.randomUUID() + "-";
        return factory -> factory.setTransactionIdPrefix(prefix);
    }

    public void send(List<InventoryEvent> events) {
        kafka.executeInTransaction(tx -> {
            // Pipeline the sends in version order. A failed send aborts the entire Kafka batch.
            var results = events.stream()
                    .map(event -> {
                        var record = new ProducerRecord<>(topic, event.key(), json.writeValueAsString(event));
                        record.headers().add(RequestTelemetry.HEADER, event.correlationId().getBytes(StandardCharsets.US_ASCII));
                        return tx.send(record);
                    })
                    .toArray(CompletableFuture<?>[]::new);
            CompletableFuture.allOf(results).join();
            return null;
        });
    }
}
