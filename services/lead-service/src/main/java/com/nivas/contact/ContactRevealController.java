package com.nivas.contact;

import java.util.UUID;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.nivas.contact.ContactRevealDtos.ContactRevealRequest;
import com.nivas.contact.ContactRevealDtos.ContactRevealResponse;
import com.nivas.security.CurrentUser;
import com.nivas.security.AppUserPrincipal;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;

/**
 * {@code POST /api/v1/properties/{id}/contact-reveal} (§3.5). Signed in only:
 * the platform answers 401 {@code unauthenticated} before this runs.
 */
@RestController
@RequestMapping("/api/v1")
@Tag(name = "Contact reveal")
public class ContactRevealController {

    private final ContactRevealService reveals;

    public ContactRevealController(ContactRevealService reveals) {
        this.reveals = reveals;
    }

    @PostMapping("/properties/{propertyId}/contact-reveal")
    @Operation(summary = "Show the seller's number to a signed-in user with a verified phone; records a lead")
    public ResponseEntity<ContactRevealResponse> reveal(@PathVariable UUID propertyId,
            @Valid @RequestBody(required = false) ContactRevealRequest request,
            @CurrentUser AppUserPrincipal principal) {
        ContactRevealResponse answer = reveals.reveal(propertyId, principal.getId(),
                request == null ? null : request.promotionToken());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate()).body(answer);
    }
}
