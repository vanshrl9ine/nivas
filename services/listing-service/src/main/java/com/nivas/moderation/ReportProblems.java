package com.nivas.moderation;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/** The report API's own errors (§3.13). */
public final class ReportProblems {

    private ReportProblems() {
    }

    /** 409 {@code already_reported}: the same user or browser reported this listing within 7 days. */
    public static final class AlreadyReported extends ApiException {
        public AlreadyReported() {
            super(HttpStatus.CONFLICT, "already_reported", "You reported this listing already");
        }
    }
}
