package com.nivas.catalog.snapshot;

import java.util.ArrayList;
import java.util.List;

import com.nivas.catalog.domain.Property;

/**
 * A 0–100 score for how complete and trustworthy a listing looks, and the list
 * of things that would raise it.
 *
 * <p>The score feeds ranking in search-service, but the more useful half is the
 * {@link Tip} list: a seller dashboard that says "add 3 more photos (+15)" gets
 * listings fixed, where a bare number just gets ignored. Weights are chosen so
 * the things buyers filter or bounce on (photos, area, locality, description)
 * dominate; nice-to-haves are worth a few points each.
 *
 * <p>Pure function of the aggregate, so it is cheap to compute on every snapshot
 * and easy to unit test.
 */
public final class ListingQuality {

    static final int TARGET_PHOTOS = 5;
    static final int GOOD_DESCRIPTION_CHARS = 200;

    private ListingQuality() {
    }

    public static Result assess(Property p) {
        List<Tip> missing = new ArrayList<>();
        int score = 0;

        int photos = p.getImages().size();
        int photoPoints = Math.min(photos, TARGET_PHOTOS) * 5;          // up to 25
        score += photoPoints;
        if (photos < TARGET_PHOTOS) {
            missing.add(new Tip("photos", "Add %d more photo%s".formatted(TARGET_PHOTOS - photos,
                    TARGET_PHOTOS - photos == 1 ? "" : "s"), 25 - photoPoints));
        }

        int descriptionLength = p.getDescription() == null ? 0 : p.getDescription().strip().length();
        if (descriptionLength >= GOOD_DESCRIPTION_CHARS) {
            score += 15;
        } else if (descriptionLength >= 60) {
            score += 7;
            missing.add(new Tip("description", "Write a fuller description (200+ characters)", 8));
        } else {
            missing.add(new Tip("description", "Describe the property in a few sentences", 15));
        }

        score += award(p.effectiveAreaSqft() != null, 15, "area", "Add the carpet or built-up area", missing);
        score += award(p.getLocality() != null, 10, "locality", "Pick the locality from the list", missing);
        score += award(p.getLatitude() != null && p.getLongitude() != null, 10, "location",
                "Drop a pin on the map", missing);
        score += award(p.getAmenities().size() >= 3, 5, "amenities", "List at least 3 amenities", missing);
        score += award(p.getFurnishing() != null, 5, "furnishing", "Say how furnished it is", missing);
        score += award(p.getFacing() != null, 3, "facing", "Add the facing direction", missing);
        score += award(p.getFloorNumber() != null && p.getTotalFloors() != null, 4, "floor",
                "Add the floor and total floors", missing);
        // Possession always has a value (it defaults to ready to move), so it
        // only counts as said when it needs no date; otherwise the date is the
        // answer a buyer is looking for.
        score += award(p.getAvailableFrom() != null
                || p.getPossessionStatus() == com.nivas.contracts.listing.PossessionStatus.READY_TO_MOVE, 3,
                "availability",
                "Say when it is available", missing);
        score += award(p.isVerified(), 5, "verified", "Get the listing verified", missing);

        missing.sort((a, b) -> Integer.compare(b.points(), a.points()));
        return new Result(Math.min(score, 100), List.copyOf(missing));
    }

    private static int award(boolean present, int points, String code, String advice, List<Tip> missing) {
        if (present) {
            return points;
        }
        missing.add(new Tip(code, advice, points));
        return 0;
    }

    /** What to do, and how many points doing it is worth. */
    public record Tip(String code, String advice, int points) {
    }

    public record Result(int score, List<Tip> tips) {
    }
}
