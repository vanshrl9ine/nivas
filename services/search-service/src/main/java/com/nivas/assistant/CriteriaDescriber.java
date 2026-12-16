package com.nivas.assistant;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import com.nivas.search.dto.SearchDtos.SearchRequest;

/**
 * Says what a search is currently asking for, in plain language.
 *
 * <p>Deliberately reads the <em>merged</em> request rather than the filters one
 * message contributed. In a conversation those differ, and reporting the delta
 * is actively misleading: after "actually make it under 3 crore" the assistant
 * would say "nothing matches budget up to ₹3cr" while the search it really ran
 * still carried the bedrooms, the locality and the facing. A user reading that
 * would widen the wrong constraint.
 */
final class CriteriaDescriber {

    private CriteriaDescriber() {
    }

    static List<String> describe(SearchRequest request) {
        List<String> parts = new ArrayList<>();

        if (request.listingType() != null) {
            parts.add(request.listingType() == com.nivas.contracts.listing.ListingType.RENT
                    ? "to rent" : "to buy");
        }
        if (notEmpty(request.bedrooms())) {
            parts.add(request.bedrooms().size() == 1
                    ? request.bedrooms().getFirst() + " bedroom"
                    : request.bedrooms() + " bedrooms");
        }
        if (request.minPrice() != null && request.maxPrice() != null) {
            parts.add("budget %s to %s".formatted(money(request.minPrice()), money(request.maxPrice())));
        } else if (request.maxPrice() != null) {
            parts.add("up to " + money(request.maxPrice()));
        } else if (request.minPrice() != null) {
            parts.add("at least " + money(request.minPrice()));
        }
        if (notEmpty(request.localitySlugs())) {
            parts.add("in " + String.join(", ", request.localitySlugs()));
        } else if (request.city() != null) {
            parts.add("in " + request.city());
        }
        if (notEmpty(request.propertyTypes())) {
            parts.add(join(request.propertyTypes()));
        }
        if (notEmpty(request.furnishing())) {
            parts.add(join(request.furnishing()));
        }
        if (notEmpty(request.amenities())) {
            parts.add("with " + join(request.amenities()));
        }
        if (notEmpty(request.possessionStatuses())) {
            parts.add(join(request.possessionStatuses()));
        }
        if (request.tenantPreference() != null) {
            parts.add("open to " + human(request.tenantPreference().name()));
        }
        if (notEmpty(request.facings())) {
            parts.add(join(request.facings()) + " facing");
        }
        if (Boolean.TRUE.equals(request.verifiedOnly())) {
            parts.add("verified only");
        }
        if (Boolean.TRUE.equals(request.reraApprovedOnly())) {
            parts.add("RERA registered");
        }
        if (Boolean.TRUE.equals(request.priceReducedOnly())) {
            parts.add("recently reduced");
        }
        if (Boolean.TRUE.equals(request.notGroundFloor())) {
            parts.add("not ground floor");
        }
        if (Boolean.TRUE.equals(request.notTopFloor())) {
            parts.add("not top floor");
        }
        if (request.minBathrooms() != null) {
            parts.add(request.minBathrooms() + "+ bathrooms");
        }
        if (request.maxAgeYears() != null) {
            parts.add("under " + request.maxAgeYears() + " years old");
        }
        if (request.newInLastDays() != null) {
            parts.add("posted in the last " + request.newInLastDays() + " days");
        }
        return parts;
    }

    private static boolean notEmpty(List<?> values) {
        return values != null && !values.isEmpty();
    }

    private static String join(List<? extends Enum<?>> values) {
        return String.join(", ", values.stream().map(v -> human(v.name())).toList());
    }

    private static String human(String constant) {
        return constant.toLowerCase().replace('_', ' ');
    }

    /** Back into the units the user typed: 45k, 3 cr, 50 lakh. */
    private static String money(BigDecimal value) {
        if (value == null) {
            return "";
        }
        if (value.compareTo(BigDecimal.valueOf(10_000_000)) >= 0) {
            return "₹" + strip(value.divide(BigDecimal.valueOf(10_000_000))) + " cr";
        }
        if (value.compareTo(BigDecimal.valueOf(100_000)) >= 0) {
            return "₹" + strip(value.divide(BigDecimal.valueOf(100_000))) + " lakh";
        }
        if (value.compareTo(BigDecimal.valueOf(1_000)) >= 0) {
            return "₹" + strip(value.divide(BigDecimal.valueOf(1_000))) + "k";
        }
        return "₹" + strip(value);
    }

    private static String strip(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
