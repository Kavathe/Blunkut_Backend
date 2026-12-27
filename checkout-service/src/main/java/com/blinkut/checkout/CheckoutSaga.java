package com.blinkut.checkout;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import static com.blinkut.checkout.InventoryClient.Command.*;

/** Orchestrates local transactions and remote commands without holding a lock over HTTP. */
@Service
public class CheckoutSaga {
    private final CheckoutStore store;
    private final InventoryClient inventory;

    public CheckoutSaga(CheckoutStore store, InventoryClient inventory) {
        this.store = store;
        this.inventory = inventory;
    }

    public CheckoutOrder checkout(String buyer, String key, UUID reservation) {
        var previous = store.replay(buyer, key, reservation);
        if (previous.isPresent()) return previous.get();
        if (inventory.send(CHECK, reservation, buyer) != InventoryClient.State.ACTIVE) {
            // The first caller could already have finished while this retry was checking the hold.
            return store.replay(buyer, key, reservation).orElseThrow(() ->
                    new ResponseStatusException(HttpStatus.CONFLICT, "Reservation is no longer active"));
        }
        return store.start(buyer, key, reservation);
    }

    public void advance(CheckoutStore.Work work) {
        switch (work.action()) {
            case CONFIRMING -> store.settle(work, inventory.send(CONFIRM, work.reservation(), work.buyer()));
            case RELEASING, RELEASING_PAID -> store.settle(work,
                    inventory.send(RELEASE, work.reservation(), work.buyer()));
            case REFUND_PENDING -> store.refund(work.id());
            default -> throw new IllegalStateException("Unexpected leased order state");
        }
    }
}
