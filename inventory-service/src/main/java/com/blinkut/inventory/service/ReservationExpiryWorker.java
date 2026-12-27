package com.blinkut.inventory.service;

import com.blinkut.inventory.entity.Reservation;
import com.blinkut.inventory.repository.ReservationRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ConditionalOnProperty(name = "inventory.expiry.enabled", havingValue = "true")
public class ReservationExpiryWorker {
    private static final Logger log = LoggerFactory.getLogger(ReservationExpiryWorker.class);
    private final ReservationRepository holds;
    private final ReservationService reservations;
    private final TransactionTemplate transaction;
    private final int batchSize;

    public ReservationExpiryWorker(ReservationRepository holds, ReservationService reservations,
                                   PlatformTransactionManager manager,
                                   @Value("${inventory.expiry.batch-size}") int batchSize,
                                   @Value("${inventory.reservation-timeout-seconds:5}") int timeout) {
        if (batchSize < 1 || batchSize > 1000 || timeout < 1) {
            throw new IllegalArgumentException("Expected batch size 1..1000 and a positive timeout");
        }
        this.holds = holds;
        this.reservations = reservations;
        this.batchSize = batchSize;
        transaction = new TransactionTemplate(manager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transaction.setTimeout(timeout);
    }

    @Scheduled(fixedDelayString = "${inventory.expiry.delay-ms}",
               initialDelayString = "${inventory.expiry.initial-delay-ms}")
    public void poll() {
        int count = runOnce();
        if (count > 0) log.info("Expired {} reservations", count);
    }

    /** Returns the number of successful expiry commits in one bounded pass. */
    public int runOnce() {
        List<UUID> failed = new ArrayList<>();
        int expired = 0;
        for (int i = 0; i < batchSize && !Thread.currentThread().isInterrupted(); i++) {
            // Remember the ID outside the transaction callback, even if commit fails.
            var claimed = new AtomicReference<UUID>();
            try {
                Reservation.Status result = transaction.execute(tx -> {
                    var next = failed.isEmpty() ? holds.claimNextDue() : holds.claimNextDueSkipping(failed);
                    if (next.isEmpty()) return null;
                    UUID id = next.get();
                    claimed.set(id);
                    // Joins this transaction. The claim lock is held through stock and outbox writes.
                    return reservations.expireIfDue(id);
                });
                if (result == null) break;
                if (result == Reservation.Status.EXPIRED) expired++;
                else failed.add(claimed.get()); // e.g. the clock shifted before the final check
            } catch (RuntimeException ex) {
                UUID id = claimed.get();
                if (id == null) {
                    log.error("Expiry scan failed before claiming a reservation, retrying next pass", ex);
                    break;
                }
                failed.add(id);
                log.error("Expiry failed for reservation {}, retrying next pass", id, ex);
            }
        }
        return expired;
    }
}
