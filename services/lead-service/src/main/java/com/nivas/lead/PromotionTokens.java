package com.nivas.lead;

import java.util.List;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.ApiException.FieldError;
import com.nivas.lead.domain.Lead;

/**
 * The {@code promotionToken} an enquiry or reveal may carry (F-08): opaque
 * here, stored and forwarded in {@code LeadEvent} for analytics to verify.
 * Longer than 512 characters is 400 {@code invalid_parameter}; blank is none.
 */
public final class PromotionTokens {

    private PromotionTokens() {
    }

    /** @return the token, or null when none was sent */
    public static String check(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        String trimmed = token.strip();
        if (trimmed.length() > Lead.MAX_PROMOTION_TOKEN) {
            throw new InvalidParameter("promotionToken",
                    "must be at most " + Lead.MAX_PROMOTION_TOKEN + " characters");
        }
        return trimmed;
    }

    /** 400 {@code invalid_parameter} naming the field. */
    public static final class InvalidParameter extends ApiException {
        public InvalidParameter(String field, String message) {
            super(HttpStatus.BAD_REQUEST, "invalid_parameter", field + " " + message,
                    List.of(new FieldError(field, message)));
        }
    }
}
