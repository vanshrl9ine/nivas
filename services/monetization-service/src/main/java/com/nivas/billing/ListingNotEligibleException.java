package com.nivas.billing;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/**
 * 400 {@code listing_not_eligible} (§3.14, BE2-20): the listing a checkout or a
 * placement move names cannot be promoted, because it is not live or is not
 * the caller's.
 */
public class ListingNotEligibleException extends ApiException {

    public static final String CODE = "listing_not_eligible";

    public ListingNotEligibleException(String message) {
        super(HttpStatus.BAD_REQUEST, CODE, message);
    }
}
