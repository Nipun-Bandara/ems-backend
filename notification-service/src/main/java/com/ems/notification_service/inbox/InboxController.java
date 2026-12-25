package com.ems.notification_service.inbox;

import com.ems.notification_service.inbox.InboxService.*;
import java.time.Instant;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** The only gateway-routed API of this service. The caller is always the recipient. */
@RestController
@RequestMapping("/api/notifications")
public class InboxController {
    private final InboxService inbox;

    public InboxController(InboxService inbox) {
        this.inbox = inbox;
    }

    private static long user(Authentication actor) {
        return Long.parseLong(actor.getName());
    }

    @GetMapping("/me")
    public NotificationPage mine(
            Authentication actor,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "false") boolean unreadOnly) {
        return inbox.list(user(actor), page, limit, unreadOnly);
    }

    @GetMapping("/unread-count")
    public UnreadCount unread(Authentication actor) {
        return inbox.unread(user(actor));
    }

    @PatchMapping("/{id}/read")
    public Notification read(Authentication actor, @PathVariable UUID id) {
        return inbox.markRead(user(actor), id);
    }

    @PostMapping("/read-all")
    public ReadAll readAll(
            Authentication actor,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant before) {
        return inbox.markAllRead(user(actor), before);
    }
}
