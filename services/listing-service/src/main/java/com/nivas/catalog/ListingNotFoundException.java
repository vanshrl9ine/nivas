package com.nivas.catalog;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/** 404 {@code listing_not_found}: no such listing, or one the public may not see. */
public class ListingNotFoundException extends ApiException {

    public ListingNotFoundException(String message) {
        super(HttpStatus.NOT_FOUND, "listing_not_found", message);
    }
}
