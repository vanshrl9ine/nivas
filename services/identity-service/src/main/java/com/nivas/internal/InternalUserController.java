package com.nivas.internal;

import java.util.Set;
import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.admin.UserRepublisher;
import com.nivas.auth.UserRepository;
import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.ForbiddenException;
import com.nivas.security.ServicePrincipal;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;

/** Service-token only: the platform guards {@code /internal/**}; the gateway never routes it. */
@RestController
@RequestMapping("/internal/users")
@Tag(name = "Internal: accounts")
public class InternalUserController {

    /**
     * The services whose decisions hang on a verified phone: listing counts a
     * report towards auto-hide (W3-QA1-BE1-1), lead shows a seller's number
     * (W3-QA1-BE3-3). Any other service token is refused.
     */
    static final Set<String> PHONE_VERIFICATION_CALLERS = Set.of("listing-service", "lead-service");

    /** Whether the account's phone is verified now. Never the number itself. */
    public record PhoneVerification(UUID userId, boolean phoneVerified) {
    }

    private final UserRepublisher republisher;
    private final UserRepository users;

    public InternalUserController(UserRepublisher republisher, UserRepository users) {
        this.republisher = republisher;
        this.users = users;
    }

    @PostMapping("/republish")
    @Operation(summary = "Re-send every account on nivas.user.v1 so replicas fill on an existing database")
    public UserRepublisher.Result republish(Authentication caller) {
        return republisher.republishAll(caller == null ? "service" : "service " + caller.getName());
    }

    /**
     * For a decision a stale replica must not make on its own (DEC-108 b): the
     * replicas trail a verification by up to a second, so a caller whose replica
     * says "not verified" asks here before refusing. A disabled account reads as
     * not verified, as it does on {@code nivas.user.v1}. 404 {@code user_not_found}
     * for an unknown id.
     */
    @GetMapping("/{userId}/phone-verification")
    @Transactional(readOnly = true)
    @Operation(summary = "Whether an account's phone is verified now (listing-service and lead-service only)")
    public ResponseEntity<PhoneVerification> phoneVerification(@PathVariable UUID userId, Authentication caller) {
        // The calling service is the token's subject; a person's token has no ServicePrincipal.
        if (caller == null || !(caller.getPrincipal() instanceof ServicePrincipal service)
                || !PHONE_VERIFICATION_CALLERS.contains(service.clientId())) {
            throw new ForbiddenException("This service may not read phone verification");
        }
        return users.findById(userId)
                .map(user -> ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                        .body(new PhoneVerification(userId, user.isEnabled() && user.isPhoneVerified())))
                .orElseThrow(UserNotFound::new);
    }

    /** 404 {@code user_not_found}. */
    static class UserNotFound extends ApiException {
        UserNotFound() {
            super(HttpStatus.NOT_FOUND, "user_not_found", "No such account");
        }
    }
}
