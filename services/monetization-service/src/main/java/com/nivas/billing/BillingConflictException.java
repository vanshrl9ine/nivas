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
    /** The same Idempotency-Key was sent for a different checkout (BE2-08). */
    public static final String IDEMPOTENCY_KEY_REUSED = "idempotency_key_reused";
    /** Cancel of an order that is no longer PENDING (§3.14, BE2-19). */
    public static final String ORDER_NOT_PENDING = "order_not_pending";
    /** Retry of an order that is not FAILED, EXPIRED or CANCELLED (§3.14, BE2-19). */
    public static final String ORDER_NOT_RETRYABLE = "order_not_retryable";
    /** A placement moved to a listing outside the scope it was booked for (§3.14, BE2-20). */
    public static final String SCOPE_MISMATCH = "scope_mismatch";
    /** A placement moved to a listing that already holds one on the same surface (§3.14, BE2-20). */
    public static final String ALREADY_PROMOTED = "already_promoted";
    /** Move or end of a placement that is no longer running or still to run (BE2-20). */
    public static final String PLACEMENT_NOT_ACTIVE = "placement_not_active";

    public BillingConflictException(String code, String message) {
        super(HttpStatus.CONFLICT, code, message);
    }
}
