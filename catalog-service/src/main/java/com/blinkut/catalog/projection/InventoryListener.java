package com.blinkut.catalog.projection;

import com.blinkut.catalog.read.CatalogCache;
import java.time.DateTimeException;
import java.util.ArrayList;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import com.blinkut.catalog.RequestTelemetry;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.stereotype.Component;
import org.springframework.util.backoff.FixedBackOff;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
public class InventoryListener {
    private static final Logger log = LoggerFactory.getLogger(InventoryListener.class);
    private final ObjectMapper json;
    private final CatalogProjection projection;
    private final CatalogCache cache;

    public InventoryListener(ObjectMapper json, CatalogProjection projection, CatalogCache cache) {
        this.json = json;
        this.projection = projection;
        this.cache = cache;
    }

    @Bean
    static DefaultErrorHandler catalogRetries() {
        // Never silently skip a database failure after a finite number of retries.
        return new DefaultErrorHandler((record, error) -> { throw new IllegalStateException(error); },
                new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS));
    }

    private String correlation(ConsumerRecord<?, ?> record) {
        var header = record.headers().lastHeader(RequestTelemetry.HEADER);
        byte[] bytes = header == null ? null : header.value();
        return RequestTelemetry.safeId(bytes == null || bytes.length > 64 ? null
                : new String(bytes, StandardCharsets.US_ASCII));
    }

    @KafkaListener(topics = "blinkut.inventory.v1", batch = "true")
    public void consume(List<ConsumerRecord<String, String>> records) {
        var valid = new ArrayList<InventorySnapshot>();
        var rejected = new ArrayList<CatalogProjection.Rejected>();
        for (var r : records) {
            try {
                if (r.value() == null) throw new IllegalArgumentException("Missing snapshot");
                valid.add(InventorySnapshot.parse(json.readTree(r.value()), r.key()));
            } catch (JacksonException | IllegalArgumentException | ArithmeticException | DateTimeException ex) {
                rejected.add(new CatalogProjection.Rejected(r.topic(), r.partition(), r.offset()));
                log.atWarn().addKeyValue(RequestTelemetry.ID, correlation(r))
                        .log("Invalid inventory record topic={} partition={} offset={}", r.topic(), r.partition(), r.offset());
            }
        }
        // The transactional proxy commits before returning to this method.
        var stores = projection.apply(valid, rejected);
        cache.invalidate(stores);
        // Each record in a single Kafka batch can originate from a different request.
        for (var record : records) {
            log.atInfo().addKeyValue("event", "inventory_record_processed")
                    .addKeyValue(RequestTelemetry.ID, correlation(record))
                    .addKeyValue("partition", record.partition()).addKeyValue("offset", record.offset())
                    .log("Inventory batch committed");
        }
        // Spring Kafka commits the batch offsets only after this listener returns.
    }
}
