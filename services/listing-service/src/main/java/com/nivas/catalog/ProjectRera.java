package com.nivas.catalog;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.nivas.common.exception.ApiException;
import com.nivas.common.exception.ValidationException;
import com.nivas.contracts.listing.ListingType;
import com.nivas.contracts.listing.PossessionStatus;

/**
 * The project RERA rule (F-30, BE1-16): an under-construction home for sale in
 * a state listed in {@code NIVAS_RERA_REQUIRED_STATES} needs the project's RERA
 * registration id. Legal confirms the list, so it is configuration, empty by
 * default.
 *
 * <p>The list takes state codes ({@code MH}) or names ({@code Maharashtra}), in
 * any case, separated by commas. A listing stores its state as a name.
 */
@Component
public class ProjectRera {

    public static final String CODE = "project_rera_required";

    /** Vehicle-registration style codes of the states and union territories. */
    static final Map<String, String> STATE_CODES = Map.ofEntries(
            Map.entry("AN", "Andaman and Nicobar Islands"), Map.entry("AP", "Andhra Pradesh"),
            Map.entry("AR", "Arunachal Pradesh"), Map.entry("AS", "Assam"), Map.entry("BR", "Bihar"),
            Map.entry("CH", "Chandigarh"), Map.entry("CG", "Chhattisgarh"),
            Map.entry("DH", "Dadra and Nagar Haveli and Daman and Diu"), Map.entry("DL", "Delhi"),
            Map.entry("GA", "Goa"), Map.entry("GJ", "Gujarat"), Map.entry("HR", "Haryana"),
            Map.entry("HP", "Himachal Pradesh"), Map.entry("JK", "Jammu and Kashmir"), Map.entry("JH", "Jharkhand"),
            Map.entry("KA", "Karnataka"), Map.entry("KL", "Kerala"), Map.entry("LA", "Ladakh"),
            Map.entry("LD", "Lakshadweep"), Map.entry("MP", "Madhya Pradesh"), Map.entry("MH", "Maharashtra"),
            Map.entry("MN", "Manipur"), Map.entry("ML", "Meghalaya"), Map.entry("MZ", "Mizoram"),
            Map.entry("NL", "Nagaland"), Map.entry("OD", "Odisha"), Map.entry("PY", "Puducherry"),
            Map.entry("PB", "Punjab"), Map.entry("RJ", "Rajasthan"), Map.entry("SK", "Sikkim"),
            Map.entry("TN", "Tamil Nadu"), Map.entry("TG", "Telangana"), Map.entry("TR", "Tripura"),
            Map.entry("UP", "Uttar Pradesh"), Map.entry("UK", "Uttarakhand"), Map.entry("WB", "West Bengal"));

    /** Older or alternative spellings still met in configuration. */
    private static final Map<String, String> ALIASES = Map.of(
            "TS", "Telangana", "OR", "Odisha", "UA", "Uttarakhand", "CT", "Chhattisgarh",
            "NCT OF DELHI", "Delhi", "ORISSA", "Odisha", "PONDICHERRY", "Puducherry", "UTTARANCHAL", "Uttarakhand");

    private final Set<String> requiredStates;

    public ProjectRera(@Value("${nivas.listing.rera-required-states:}") List<String> configured) {
        this.requiredStates = normalise(configured);
    }

    static Set<String> normalise(Collection<String> configured) {
        Set<String> states = new HashSet<>();
        for (String entry : configured == null ? List.<String>of() : configured) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            String key = entry.trim().toUpperCase(Locale.ROOT);
            String name = STATE_CODES.getOrDefault(key, ALIASES.getOrDefault(key, entry.trim()));
            states.add(name.toLowerCase(Locale.ROOT));
        }
        return Set.copyOf(states);
    }

    /** Whether a listing with these fields must carry a project RERA id. */
    public boolean required(ListingType listingType, PossessionStatus possession, String state) {
        return listingType == ListingType.SALE && possession == PossessionStatus.UNDER_CONSTRUCTION
                && state != null && requiredStates.contains(state.trim().toLowerCase(Locale.ROOT));
    }

    /** @throws ValidationException 400 with {@code project_rera_required} on {@code reraId} */
    public void require(ListingType listingType, PossessionStatus possession, String state, String reraId) {
        if ((reraId == null || reraId.isBlank()) && required(listingType, possession, state)) {
            throw new ValidationException("Add the project's RERA registration number",
                    List.of(new ApiException.FieldError("reraId", CODE,
                            "is required for an under-construction home for sale in " + state)));
        }
    }
}
