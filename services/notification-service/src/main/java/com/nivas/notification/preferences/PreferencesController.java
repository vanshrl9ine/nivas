package com.nivas.notification.preferences;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.common.SignedTokens;
import com.nivas.common.exception.ApiException;
import com.nivas.notification.preferences.NotificationPreferences.CategoryPreference;
import com.nivas.notification.template.NotificationCategory;
import com.nivas.security.AppUserPrincipal;
import com.nivas.security.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.Size;

/** Notification preferences and the category unsubscribe (BE3-17, §3.16). */
@RestController
@RequestMapping("/api/v1/notifications/preferences")
@Tag(name = "Notification preferences")
public class PreferencesController {

    public static final String UNSUBSCRIBE_PATH = "/api/v1/notifications/preferences/unsubscribe";

    public record Preferences(@Size(max = 10) List<CategoryPreference> categories) {
    }

    public record UnsubscribeRequest(@Size(max = 2048) String token) {
    }

    private final NotificationPreferences preferences;
    private final SignedTokens tokens;

    public PreferencesController(NotificationPreferences preferences, SignedTokens tokens) {
        this.preferences = preferences;
        this.tokens = tokens;
    }

    @GetMapping
    @Operation(summary = "The caller's notification preferences, per category and channel")
    public ResponseEntity<Preferences> get(@CurrentUser AppUserPrincipal principal) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(new Preferences(preferences.forUser(principal.getId())));
    }

    /** Locked categories and unknown keys are ignored; fields left out keep their value. */
    @PutMapping
    @Operation(summary = "Change notification preferences")
    public ResponseEntity<Preferences> put(@CurrentUser AppUserPrincipal principal,
            @RequestBody Preferences request) {
        preferences.update(principal.getId(), request.categories() == null ? List.of() : request.categories());
        return get(principal);
    }

    /**
     * Public: the signed token is the credential. Takes JSON {@code {token}} from
     * the web page, or RFC 8058 one-click (a form POST with {@code ?t=}).
     */
    @PostMapping(path = "/unsubscribe", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Turn email off for the category in an unsubscribe token")
    public ResponseEntity<Void> unsubscribe(@RequestBody UnsubscribeRequest request) {
        return unsubscribe(request.token());
    }

    @PostMapping(path = "/unsubscribe", consumes = { MediaType.APPLICATION_FORM_URLENCODED_VALUE,
            MediaType.MULTIPART_FORM_DATA_VALUE, MediaType.TEXT_PLAIN_VALUE })
    @Operation(summary = "RFC 8058 one-click category unsubscribe")
    public ResponseEntity<Void> oneClick(@RequestParam("t") String token) {
        return unsubscribe(token);
    }

    private ResponseEntity<Void> unsubscribe(String token) {
        Optional<Map<String, Object>> claims = token == null || token.isBlank() ? Optional.empty()
                : tokens.verify(SignedTokens.UNSUBSCRIBE, token.strip());
        NotificationCategory category = claims.map(c -> c.get("c")).map(Object::toString)
                .map(NotificationPreferences::choosable).orElse(null);
        UUID recipient = claims.map(c -> c.get("r")).map(Object::toString).map(PreferencesController::uuid)
                .orElse(null);
        if (category == null || recipient == null) {
            throw new InvalidToken();
        }
        preferences.emailOff(recipient, category);
        return ResponseEntity.noContent().build();
    }

    private static UUID uuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    /** 400 {@code invalid_token}: a bad, expired or tampered unsubscribe link. */
    static final class InvalidToken extends ApiException {
        InvalidToken() {
            super(org.springframework.http.HttpStatus.BAD_REQUEST, "invalid_token",
                    "This unsubscribe link is not valid. Change your choices on the account page instead.");
        }
    }
}
