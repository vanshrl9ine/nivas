package com.nivas.savedsearch;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * §3.15 unsubscribe endpoints, public (the token is the credential). GET only
 * reads (DEC-16: no state change on GET); the page POSTs, and mail clients use
 * the RFC 8058 one-click POST.
 */
@RestController
@RequestMapping("/api/v1/saved-searches/unsubscribe")
@Tag(name = "Saved searches", description = "Stored filter sets, optionally alerting")
public class AlertUnsubscribeController {

    public record UnsubscribeRequest(@NotBlank @Size(max = 2048) String token, AlertUnsubscribe.Scope scope) {
    }

    private final AlertUnsubscribe unsubscribe;

    public AlertUnsubscribeController(AlertUnsubscribe unsubscribe) {
        this.unsubscribe = unsubscribe;
    }

    @GetMapping("/preview")
    @Operation(summary = "What an unsubscribe link would turn off; changes nothing")
    public ResponseEntity<AlertUnsubscribe.Preview> preview(@RequestParam(name = "t", required = false) String token) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(unsubscribe.preview(token));
    }

    @PostMapping
    @Operation(summary = "Turn off alerts for this saved search, or for all of its owner's searches")
    public ResponseEntity<Void> unsubscribe(@Valid @RequestBody UnsubscribeRequest request) {
        unsubscribe.unsubscribe(request.token(),
                request.scope() == null ? AlertUnsubscribe.Scope.SEARCH : request.scope());
        return ResponseEntity.noContent().build();
    }

    /** RFC 8058: the mail client POSTs {@code List-Unsubscribe=One-Click} to the header's URL. */
    @PostMapping("/one-click")
    @Operation(summary = "RFC 8058 one-click unsubscribe for this saved search")
    public ResponseEntity<Void> oneClick(@RequestParam(name = "t", required = false) String token) {
        unsubscribe.unsubscribe(token, AlertUnsubscribe.Scope.SEARCH);
        return ResponseEntity.noContent().build();
    }
}
