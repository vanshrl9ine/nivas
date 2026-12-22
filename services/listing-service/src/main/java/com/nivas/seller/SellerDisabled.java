package com.nivas.seller;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/**
 * The seller's account was deactivated or deleted, but their access token has
 * not run out yet: 403 {@code seller_disabled}.
 */
public class SellerDisabled extends ApiException {

    static final String CODE = "seller_disabled";

    SellerDisabled() {
        super(HttpStatus.FORBIDDEN, CODE,
                "This account is deactivated, so its listings can't be added, edited or published.");
    }
}
