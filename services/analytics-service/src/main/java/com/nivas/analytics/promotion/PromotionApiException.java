package com.nivas.analytics.promotion;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/** The stable error codes of the promotion endpoints (§3.11). */
public class PromotionApiException extends ApiException {

    public static final String INVALID_TOKEN = "invalid_token";
    public static final String INVALID_PARAMETER = "invalid_parameter";
    public static final String EDGE_ONLY = "edge_only";

    PromotionApiException(HttpStatus status, String code, String message) {
        super(status, code, message);
    }

    static PromotionApiException invalidToken(String message) {
        return new PromotionApiException(HttpStatus.BAD_REQUEST, INVALID_TOKEN, message);
    }

    static PromotionApiException invalidParameter(String message) {
        return new PromotionApiException(HttpStatus.BAD_REQUEST, INVALID_PARAMETER, message);
    }

    static PromotionApiException edgeOnly() {
        return new PromotionApiException(HttpStatus.UNAUTHORIZED, EDGE_ONLY,
                "Only the website's own server may record a link click");
    }
}
