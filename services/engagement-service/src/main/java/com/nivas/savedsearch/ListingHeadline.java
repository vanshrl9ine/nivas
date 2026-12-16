package com.nivas.savedsearch;

import java.util.Locale;

/**
 * The generated name of a listing in alerts (review B3-W2-2, as the web's
 * cards do per DEC-52 b): property type, BHK, rent or sale, locality and city,
 * for example "2 BHK Apartment for rent in Indiranagar, Bengaluru". The
 * seller's own title never goes into an email or in-app alert, because it is
 * free text that can carry a phone number or an email address. The place
 * names go through {@link ContactRedaction} as well.
 */
public final class ListingHeadline {

    private ListingHeadline() {
    }

    public static String of(String propertyType, Short bedrooms, String listingType, String localityName,
            String city) {
        StringBuilder out = new StringBuilder();
        String type = typeName(propertyType);
        if (bedrooms != null && bedrooms > 0 && hasRooms(propertyType)) {
            out.append(bedrooms).append(" BHK ");
        }
        out.append(type);
        if ("RENT".equals(listingType)) {
            out.append(" for rent");
        } else if ("SALE".equals(listingType)) {
            out.append(" for sale");
        }
        String place = place(clean(localityName), clean(city));
        if (place != null) {
            out.append(" in ").append(place);
        }
        return out.toString();
    }

    private static boolean hasRooms(String propertyType) {
        return propertyType == null || switch (propertyType) {
            case "PLOT", "OFFICE", "SHOP", "STUDIO" -> false;
            default -> true;
        };
    }

    private static String typeName(String propertyType) {
        if (propertyType == null || propertyType.isBlank()) {
            return "Home";
        }
        return switch (propertyType) {
            case "APARTMENT" -> "Apartment";
            case "INDEPENDENT_HOUSE" -> "Independent House";
            case "VILLA" -> "Villa";
            case "PLOT" -> "Plot";
            case "STUDIO" -> "Studio";
            case "PENTHOUSE" -> "Penthouse";
            case "OFFICE" -> "Office";
            case "SHOP" -> "Shop";
            default -> "Home";
        };
    }

    private static String clean(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String redacted = ContactRedaction.redact(value.strip());
        return redacted.contains(ContactRedaction.HIDDEN) ? null : redacted;
    }

    private static String place(String locality, String city) {
        if (locality != null && city != null && !locality.toLowerCase(Locale.ROOT).equals(city.toLowerCase(
                Locale.ROOT))) {
            return locality + ", " + city;
        }
        return locality != null ? locality : city;
    }
}
