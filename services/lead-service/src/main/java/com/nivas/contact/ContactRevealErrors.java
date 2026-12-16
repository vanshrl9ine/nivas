package com.nivas.contact;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/** The §3.5 error answers of a contact reveal, each with its own {@code code}. */
public final class ContactRevealErrors {

    private ContactRevealErrors() {
    }

    /** 404: unknown, or not ACTIVE (sold, rented, archived, expired, draft). */
    public static final class ListingNotFound extends ApiException {
        public ListingNotFound() {
            super(HttpStatus.NOT_FOUND, "listing_not_found", "This listing is not available");
        }
    }

    /** 403: only accounts with an OTP-verified phone may see a seller's number (DEC-01). */
    public static final class PhoneVerificationRequired extends ApiException {
        public PhoneVerificationRequired() {
            super(HttpStatus.FORBIDDEN, "phone_verification_required",
                    "Verify your phone number to see the seller's contact details");
        }
    }

    /** 403: the seller takes enquiries only (no number on the account; F-46 adds the listing preference). */
    public static final class SellerEnquiriesOnly extends ApiException {
        public SellerEnquiriesOnly() {
            super(HttpStatus.FORBIDDEN, "seller_enquiries_only", "This seller prefers enquiries; send one instead");
        }
    }

    /** 409: revealing your own number would only inflate your own lead count. */
    public static final class OwnListing extends ApiException {
        public OwnListing() {
            super(HttpStatus.CONFLICT, "own_listing", "This is your own listing");
        }
    }

    /** 503: what a reveal needs could not be looked up; fails closed. */
    public static final class TemporarilyUnavailable extends ApiException {
        public TemporarilyUnavailable() {
            super(HttpStatus.SERVICE_UNAVAILABLE, "temporarily_unavailable",
                    "Contact details cannot be shown right now. Try again shortly.");
        }
    }
}
