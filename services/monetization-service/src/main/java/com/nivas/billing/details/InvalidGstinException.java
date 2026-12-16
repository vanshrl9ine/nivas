package com.nivas.billing.details;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/** 400 {@code invalid_gstin}: wrong format, unknown state code or a failed check character (§3.14, T-26). */
public class InvalidGstinException extends ApiException {

    public InvalidGstinException() {
        super(HttpStatus.BAD_REQUEST, "invalid_gstin", "Check the GSTIN");
    }
}
