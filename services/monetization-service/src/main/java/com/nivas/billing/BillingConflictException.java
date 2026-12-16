package com.nivas.billing;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/**
 * A 409 with its own stable {@code code}, for the checkout refusals the web
 * branches on ({@code package_unavailable}, {@code paid_plans_disabled}).
 * The shared {@code ConflictException} always says {@code conflict}, which a
 * client cannot tell apart from "sold out" or "too many live listings".
 */
public class BillingConflictException extends ApiException {

    public static final String PACKAGE_UNAVAILABLE = "package_unavailable";
    public static final String PAID_PLANS_DISABLED = "paid_plans_disabled";
    /** Not enough free slots in the listing's scope for the package's dates (§3.14). */
    public static final String SOLD_OUT = "sold_out";

    public BillingConflictException(String code, String message) {
        super(HttpStatus.CONFLICT, code, message);
    }
}
