package com.nivas.lead;

import com.nivas.common.exception.ForbiddenException;
import com.nivas.contracts.identity.Role;
import com.nivas.listing.ListingRef;
import com.nivas.security.AppUserPrincipal;

/** Who may see what. Ownership comes from the listing replica, never from the request. */
public final class LeadAccess {

    private LeadAccess() {
    }

    public static boolean isOwner(ListingRef listing, AppUserPrincipal principal) {
        return principal != null && listing.isOwnedBy(principal.getId());
    }

    public static void requireCanSeeLeads(ListingRef listing, AppUserPrincipal principal) {
        if (isOwner(listing, principal) || (principal != null && principal.getRole() == Role.ADMIN)) {
            return;
        }
        // Leads carry the enquirer's phone and email. Anyone but the listing's
        // owner reading them would be a straightforward data leak.
        throw new ForbiddenException("Only the listing owner can see its enquiries");
    }

    /**
     * Notes and reminders are the owner's working space; unlike the lead itself,
     * not even an admin needs them to moderate.
     */
    public static void requireOwner(ListingRef listing, AppUserPrincipal principal) {
        if (!isOwner(listing, principal)) {
            throw new ForbiddenException("Only the listing owner can manage this enquiry");
        }
    }
}
