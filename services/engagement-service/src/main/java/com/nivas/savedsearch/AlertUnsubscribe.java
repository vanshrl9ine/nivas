package com.nivas.savedsearch;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.nivas.common.SignedTokens;
import com.nivas.common.exception.ApiException;
import com.nivas.savedsearch.domain.SavedSearch;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * Unsubscribing from saved-search alerts without signing in (F-17, DEC-16).
 *
 * <p>The token comes from the alert email and names one saved search ({@code s});
 * the owner is read from that search, so no user id travels in any URL. Turning
 * alerts off sets the frequency to OFF and keeps the search. A tampered or
 * expired token is 400 {@code invalid_token}; a valid token for a search that
 * has since been deleted unsubscribes nothing and still answers 204, so the
 * page never tells a stranger what exists.
 */
@Service
public class AlertUnsubscribe {

    private static final Logger log = LoggerFactory.getLogger(AlertUnsubscribe.class);

    /** The token's claim: the saved search's id. */
    static final String SEARCH_CLAIM = "s";

    public enum Scope { SEARCH, ALL }

    public record Preview(String searchName, List<Scope> scopes) {
    }

    public static class InvalidToken extends ApiException {
        public InvalidToken() {
            super(HttpStatus.BAD_REQUEST, "invalid_token", "This unsubscribe link is not valid. Manage your alerts "
                    + "from your saved searches instead.");
        }
    }

    private final SignedTokens tokens;
    private final SavedSearchRepository repository;
    private final MeterRegistry meters;

    public AlertUnsubscribe(SignedTokens tokens, SavedSearchRepository repository, MeterRegistry meters) {
        this.tokens = tokens;
        this.repository = repository;
        this.meters = meters;
    }

    @Transactional(readOnly = true)
    public Preview preview(String token) {
        Optional<SavedSearch> saved = repository.findById(searchId(token));
        return saved.map(s -> new Preview(s.getName(), List.of(Scope.SEARCH, Scope.ALL)))
                .orElseGet(() -> new Preview(null, List.of()));
    }

    /** @return how many searches were turned off */
    @Transactional
    public int unsubscribe(String token, Scope scope) {
        UUID id = searchId(token);
        Optional<SavedSearch> saved = repository.findById(id);
        if (saved.isEmpty()) {
            return 0;
        }
        List<SavedSearch> targets = scope == Scope.ALL ? repository.findByUserId(saved.get().getUserId())
                : List.of(saved.get());
        int changed = 0;
        for (SavedSearch search : targets) {
            if (search.getAlertFrequency().alerts()) {
                search.turnAlertsOff();
                repository.save(search);
                changed++;
            }
        }
        meters.counter("alert_unsubscribed_total", "scope", scope.name().toLowerCase(java.util.Locale.ROOT))
                .increment();
        log.info("Saved search {} unsubscribed (scope {}): {} turned off", id, scope, changed);
        return changed;
    }

    private UUID searchId(String token) {
        if (token == null || token.isBlank()) {
            throw new InvalidToken();
        }
        Map<String, Object> claims = tokens.verify(SignedTokens.UNSUBSCRIBE, token.strip())
                .orElseThrow(InvalidToken::new);
        Object id = claims.get(SEARCH_CLAIM);
        try {
            return UUID.fromString(String.valueOf(id));
        } catch (IllegalArgumentException ex) {
            // A valid unsub token minted for something else (a notification category).
            throw new InvalidToken();
        }
    }
}
