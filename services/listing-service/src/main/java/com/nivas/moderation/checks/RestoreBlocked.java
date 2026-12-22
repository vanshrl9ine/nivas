package com.nivas.moderation.checks;

import java.util.List;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/**
 * A moderator tried to put a listing back live (restore, or dismissing the
 * reports that hid it) and it fails a publish check (B1-W3-1, DEC-99 a) or its
 * seller's plan is full (B1-W2-9) or account is disabled: 409
 * {@code publish_check_failed}, with the checks in {@code errors}. Nothing
 * changes; the listing stays held or taken down until its seller fixes it.
 */
public class RestoreBlocked extends ApiException {

    static final String CODE = "publish_check_failed";

    public RestoreBlocked(List<FieldError> errors) {
        super(HttpStatus.CONFLICT, CODE,
                "This listing fails a publish check and stays off the site until its seller fixes it", errors);
    }
}
