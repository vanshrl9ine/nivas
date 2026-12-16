package com.nivas.notification.inbox;

import java.util.Map;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.PageResponse;
import com.nivas.common.exception.NotFoundException;
import com.nivas.notification.inbox.InAppInbox.Item;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

/**
 * The signed-in user's in-app notifications. There is no recipient parameter
 * anywhere: the recipient is always the caller.
 */
@RestController
@Validated
@RequestMapping("/api/v1/notifications")
@Tag(name = "Notifications", description = "The signed-in user's in-app inbox")
public class InboxController {

    private final InAppInbox inbox;

    public InboxController(InAppInbox inbox) {
        this.inbox = inbox;
    }

    @GetMapping
    @Operation(summary = "Inbox, unread first, newest first")
    public PageResponse<Item> list(
            @CurrentUser AppUserPrincipal principal,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        UUID me = principal.getId();
        return PageResponse.of(inbox.page(me, page, size), page, size, inbox.count(me));
    }

    @GetMapping("/unread-count")
    @Operation(summary = "Number of unread notifications, for the badge")
    public Map<String, Long> unreadCount(@CurrentUser AppUserPrincipal principal) {
        return Map.of("count", inbox.unreadCount(principal.getId()));
    }

    @PostMapping("/{id}/read")
    @Operation(summary = "Mark one notification read")
    public ResponseEntity<Void> markRead(@CurrentUser AppUserPrincipal principal, @PathVariable UUID id) {
        // Someone else's id answers 404, not 403, so ids cannot be probed.
        inbox.markRead(principal.getId(), id).orElseThrow(() -> NotFoundException.of("Notification", id));
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/read-all")
    @Operation(summary = "Mark every notification read")
    public Map<String, Integer> markAllRead(@CurrentUser AppUserPrincipal principal) {
        return Map.of("updated", inbox.markAllRead(principal.getId()));
    }
}
