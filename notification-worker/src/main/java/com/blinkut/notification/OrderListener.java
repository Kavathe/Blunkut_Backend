package com.blinkut.notification;

import org.apache.kafka.clients.consumer.ConsumerRecord;
import com.blinkut.notification.RequestTelemetry;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Profile;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.stereotype.Component;
import org.springframework.util.backoff.FixedBackOff;

@Component
@Profile("!replay")
public class OrderListener {
    private static final Logger log = LoggerFactory.getLogger(OrderListener.class);
    private final NotificationStore store;

    public OrderListener(NotificationStore store) { this.store = store; }

    @Bean
    static DefaultErrorHandler notificationRetries() {
        // A failed database commit must not silently advance the Kafka offset.
        return new DefaultErrorHandler((record, cause) -> { throw new IllegalStateException(cause); },
                new FixedBackOff(1000, FixedBackOff.UNLIMITED_ATTEMPTS));
    }

    private String correlation(ConsumerRecord<?, ?> record) {
        var header = record.headers().lastHeader(RequestTelemetry.HEADER);
        byte[] bytes = header == null ? null : header.value();
        return RequestTelemetry.safeId(bytes == null || bytes.length > 64 ? null
                : new String(bytes, StandardCharsets.US_ASCII));
    }

    @KafkaListener(id = "order-inbox", idIsGroup = false, topics = "${notifications.topic}")
    public void consume(ConsumerRecord<byte[],byte[]> record) {
        try (var ignored = org.slf4j.MDC.putCloseable(RequestTelemetry.ID, correlation(record))) {
            process(record);
        }
    }

    private void process(ConsumerRecord<byte[], byte[]> record) {
        var result = store.accept(record);
        if (result == NotificationStore.Result.INVALID_EVENT || result == NotificationStore.Result.IDENTITY_CONFLICT) {
            log.warn("order_quarantined topic={} partition={} offset={} reason={}",
                    record.topic(), record.partition(), record.offset(), result);
        } else {
            log.atInfo().addKeyValue("event", "notification_processed").addKeyValue("result", result.name())
                    .addKeyValue("partition", record.partition()).addKeyValue("offset", record.offset())
                    .log("Order event processed");
        }
        // RECORD acknowledgement happens after the store transaction has committed.
    }
}
