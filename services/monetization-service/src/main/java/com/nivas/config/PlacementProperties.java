package com.nivas.config;

import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import com.nivas.placement.domain.Surface;

/**
 * The surface delivery gate (PL-10, DEC-12): which placement surfaces have
 * actually been delivered, and so may be sold.
 *
 * <p>A package is on sale only when every surface it books is live. A surface
 * goes live when its UAT passes and ops add it to
 * {@code NIVAS_PLACEMENT_SURFACES_LIVE}; one that misses the cycle simply stays
 * out of the list, which keeps its package off sale. That is the only way a
 * package is taken off sale: nothing is deactivated in the catalogue.
 *
 * <p>The gate controls <em>sale</em> only. Serving and counting ignore it, so a
 * placement bought while its surface was live keeps running if the surface is
 * later removed, and UAT can exercise a surface before it goes on sale.
 *
 * @param surfacesLive  the delivered surfaces; defaults to the three city and
 *                      national home surfaces that were live before round 2.
 *                      Unknown names fail start-up rather than silently gating
 *                      or un-gating something.
 * @param emailProvider the notification email provider ({@code NIVAS_EMAIL_PROVIDER}).
 *                      {@link Surface#ALERT_EMAIL} additionally needs real email
 *                      ({@code smtp}): an alert sponsorship sold while alerts only
 *                      go to a log would never be seen by anyone.
 */
@ConfigurationProperties(prefix = "nivas.placements")
public record PlacementProperties(
        @DefaultValue({ "CITY_HOME_HERO", "CITY_HOME_FEATURED", "NATIONAL_HOME_HERO" }) Set<Surface> surfacesLive,
        @DefaultValue("logging") String emailProvider) {

    /** The email provider value that counts as a real channel. */
    public static final String SMTP = "smtp";

    public PlacementProperties {
        surfacesLive = surfacesLive == null ? Set.of() : Set.copyOf(surfacesLive);
        emailProvider = emailProvider == null ? "" : emailProvider.trim();
    }

    /** Whether alert emails really go out, which ALERT_EMAIL inventory depends on. */
    public boolean emailChannelLive() {
        return SMTP.equalsIgnoreCase(emailProvider);
    }

    /** Whether a surface has been delivered and may be sold. */
    public boolean isLive(Surface surface) {
        if (!surfacesLive.contains(surface)) {
            return false;
        }
        return surface != Surface.ALERT_EMAIL || emailChannelLive();
    }

    /** Whether every surface in the set may be sold; an empty set (a listing pack) always may. */
    public boolean allLive(Set<Surface> surfaces) {
        return surfaces.stream().allMatch(this::isLive);
    }
}
