package com.nivas.billing;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/**
 * A payment signature that did not verify, answered with the code
 * {@code invalid_signature} (§3.14): 400 for the checkout signature a buyer's
 * browser brings back, 401 for a webhook delivery.
 */
public class PaymentSignatureException extends ApiException {

    public static final String CODE = "invalid_signature";

    private PaymentSignatureException(HttpStatus status, String message) {
        super(status, CODE, message);
    }

    public static PaymentSignatureException checkout() {
        return new PaymentSignatureException(HttpStatus.BAD_REQUEST,
                "The payment confirmation could not be verified");
    }

    public static PaymentSignatureException webhook() {
        return new PaymentSignatureException(HttpStatus.UNAUTHORIZED, "The delivery's signature did not verify");
    }
}
