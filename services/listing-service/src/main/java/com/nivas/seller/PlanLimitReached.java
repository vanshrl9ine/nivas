package com.nivas.seller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.http.HttpStatus;

import com.nivas.common.exception.ApiException;

/**
 * The seller's plan is full (PM-SELLER-01, DEC-112 c): 409 with the stable
 * code {@code plan_limit_reached} and the numbers, so the web can add its own
 * copy. The detail never mentions upgrading: listing-service cannot tell
 * whether paid plans are on, and while they are off there is nothing to buy.
 */
public class PlanLimitReached extends ApiException {

    static final String CODE = "plan_limit_reached";

    private final String plan;
    private final int allowed;
    private final long used;

    PlanLimitReached(String plan, int allowed, long used) {
        super(HttpStatus.CONFLICT, CODE, "Your plan allows %d live listing%s and you already have %d. "
                .formatted(allowed, allowed == 1 ? "" : "s", used) + "Close one to publish this.");
        this.plan = plan;
        this.allowed = allowed;
        this.used = used;
    }

    @Override
    public Map<String, Object> getExtraProperties() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("plan", plan);
        extra.put("listingsAllowed", allowed);
        extra.put("listingsUsed", used);
        return extra;
    }
}
