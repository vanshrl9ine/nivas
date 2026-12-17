package com.nivas.billing.invoice;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The GST state codes: the first two digits of every GSTIN, and the place of
 * supply on an invoice. The list is the one GST registration uses (including
 * the codes kept for states since reorganised and 97, "Other Territory").
 */
public final class GstStates {

    private static final Map<String, String> NAMES = new LinkedHashMap<>();

    static {
        String[][] rows = {
                { "01", "Jammu and Kashmir" }, { "02", "Himachal Pradesh" }, { "03", "Punjab" },
                { "04", "Chandigarh" }, { "05", "Uttarakhand" }, { "06", "Haryana" }, { "07", "Delhi" },
                { "08", "Rajasthan" }, { "09", "Uttar Pradesh" }, { "10", "Bihar" }, { "11", "Sikkim" },
                { "12", "Arunachal Pradesh" }, { "13", "Nagaland" }, { "14", "Manipur" }, { "15", "Mizoram" },
                { "16", "Tripura" }, { "17", "Meghalaya" }, { "18", "Assam" }, { "19", "West Bengal" },
                { "20", "Jharkhand" }, { "21", "Odisha" }, { "22", "Chhattisgarh" }, { "23", "Madhya Pradesh" },
                { "24", "Gujarat" }, { "26", "Dadra and Nagar Haveli and Daman and Diu" },
                { "27", "Maharashtra" }, { "29", "Karnataka" }, { "30", "Goa" }, { "31", "Lakshadweep" },
                { "32", "Kerala" }, { "33", "Tamil Nadu" }, { "34", "Puducherry" },
                { "35", "Andaman and Nicobar Islands" }, { "36", "Telangana" }, { "37", "Andhra Pradesh" },
                { "38", "Ladakh" }, { "97", "Other Territory" } };
        for (String[] row : rows) {
            NAMES.put(row[0], row[1]);
        }
    }

    private GstStates() {
    }

    public static boolean isKnown(String code) {
        return code != null && NAMES.containsKey(code);
    }

    /** The state's name, or the code itself when it is not a GST state code. */
    public static String name(String code) {
        return code == null ? null : NAMES.getOrDefault(code, code);
    }

    /** The code of a state given by name ("maharashtra", "Tamil Nadu") or by code; empty when unknown. */
    public static Optional<String> codeOf(String state) {
        if (state == null || state.isBlank()) {
            return Optional.empty();
        }
        String wanted = state.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT).replace("&", "and");
        if (NAMES.containsKey(wanted)) {
            return Optional.of(wanted);
        }
        return NAMES.entrySet().stream().filter(e -> e.getValue().toLowerCase(Locale.ROOT).equals(wanted))
                .map(Map.Entry::getKey).findFirst();
    }

    /** "Karnataka (29)": how an invoice names the place of supply. */
    public static String label(String code) {
        return isKnown(code) ? name(code) + " (" + code + ")" : code;
    }
}
