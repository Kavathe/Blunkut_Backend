package com.blinkut.checkout;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.MDC;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name = "checkout.worker-enabled", havingValue = "true")
public class SagaWorker {
    private static final Logger log = LoggerFactory.getLogger(SagaWorker.class);
    private final CheckoutStore store;
    private final CheckoutSaga saga;
    private final WebhookSignature signature;
    private final HttpClient http;
    private final ObjectMapper json;
    private final URI callback;

    public SagaWorker(CheckoutStore store, CheckoutSaga saga, WebhookSignature signature,
                      HttpClient http, ObjectMapper json, @Value("${checkout.mock-url}") URI callback) {
        this.store = store;
        this.saga = saga;
        this.signature = signature;
        this.http = http;
        this.json = json;
        this.callback = callback;
    }

    @Scheduled(fixedDelayString = "${checkout.poll-ms}")
    void advance() {
        drain(store::claimWork, work -> {
            try (var ignored = MDC.putCloseable(RequestTelemetry.ID, work.correlationId())) {
                try {
                    saga.advance(work);
                    log.atInfo().addKeyValue("event", "saga_step").addKeyValue("action", work.action().name())
                            .log("Completed saga step");
                } catch (RuntimeException failure) {
                    log.atWarn().addKeyValue("event", "saga_retry").addKeyValue("action", work.action().name())
                            .addKeyValue("error", failure.getClass().getSimpleName()).log("Will retry saga step");
                }
            } finally {
                MDC.remove("reason");
            }
        });
    }

    @Scheduled(fixedDelayString = "${checkout.poll-ms}")
    void sendPayments() {
        drain(store::claimCallbacks, job -> {
            try (var ignored = MDC.putCloseable(RequestTelemetry.ID, job.correlationId())) {
                deliver(job.event());
            }
        });
    }

    private void deliver(PaymentEvent event) {
        try {
            byte[] body = json.writeValueAsBytes(event);
            var request = HttpRequest.newBuilder(callback).timeout(Duration.ofSeconds(2))
                    .header("Content-Type", "application/json")
                    .header(RequestTelemetry.HEADER, RequestTelemetry.currentId())
                    .header("X-Signature", signature.sign(body, Instant.now().getEpochSecond()))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build();
            int code = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (code != 200) log.warn("order_id={} callback_status={} will_retry=true", event.orderId(), code);
            // The receiving transaction acknowledges the job. A lost HTTP response is harmless.
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            log.warn("order_id={} callback_retry=true error={}", event.orderId(), failure.getClass().getSimpleName());
        }
    }

    // Avoid adding a polling delay after every full batch during a burst.
    // Only one bounded batch per loop is in flight on this replica.
    private static <T> void drain(Supplier<List<T>> claim, Consumer<T> action) {
        for (int pass = 0; pass < 32 && !Thread.currentThread().isInterrupted(); pass++) {
            List<T> batch = claim.get();
            if (batch.isEmpty()) return;
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                batch.forEach(item -> pool.execute(() -> action.accept(item)));
            }
            if (batch.size() < CheckoutStore.BATCH_SIZE) return;
        }
    }
}
