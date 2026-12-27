package com.blinkut.notification;

import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class InboxController {
    private final NotificationStore store;

    public InboxController(NotificationStore store) { this.store = store; }

    public record Inbox(List<Notification.View> notifications, Long next_before) {}

    @GetMapping("/api/notifications")
    ResponseEntity<Inbox> inbox(@AuthenticationPrincipal Jwt buyer,
                                @RequestParam(defaultValue = "20") int limit,
                                @RequestParam(required = false) Long before) {
        if (limit < 1 || limit > 100 || (before != null && before <= 0)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid page size or cursor");
        }
        var results = store.list(buyer.getSubject(), before == null ? Long.MAX_VALUE : before, limit + 1);
        var page = results.subList(0, Math.min(limit, results.size()));
        Long next = results.size() > limit ? page.getLast().id() : null;
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Inbox(page, next));
    }
}
