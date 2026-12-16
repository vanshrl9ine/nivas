package com.nivas.billing;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.nivas.billing.domain.SalesPackage;
import com.nivas.config.PaymentProperties;
import com.nivas.config.PlacementProperties;
import com.nivas.placement.domain.Surface;

/**
 * What may be sold right now (BE2-13): the surface delivery gate (PL-10) and
 * the paid-plans switch (DEC-04).
 *
 * <ul>
 * <li>A package is on sale only if every surface it books has been delivered
 *     ({@link PlacementProperties#isLive}). Gated packages are left out of the
 *     pricing page and refused at checkout with 409 {@code package_unavailable}.
 *     Listing packs book no surface and are never gated.</li>
 * <li>While paid plans are off, checkout of any priced package is refused with
 *     409 {@code paid_plans_disabled}. The packages are still listed, so the
 *     pricing page can say "coming soon"; the free plan needs no checkout.</li>
 * </ul>
 *
 * <p>Sale only: nothing here is consulted when serving, counting or fulfilling.
 * An order created while its package was on sale is still fulfilled if the
 * surface is gated before the webhook arrives, and a live placement keeps
 * serving.
 */
@Component
public class SaleGate {

    private static final Logger log = LoggerFactory.getLogger(SaleGate.class);

    private final PlacementProperties placements;
    private final PaymentProperties payments;

    public SaleGate(PlacementProperties placements, PaymentProperties payments) {
        this.placements = placements;
        this.payments = payments;
        // Said once at start-up, so an operator can see what is on sale without
        // reading the environment. Names only; nothing secret here.
        Set<String> live = new TreeSet<>();
        for (Surface surface : Surface.values()) {
            if (placements.isLive(surface)) {
                live.add(surface.name());
            }
        }
        log.info("Placement surfaces on sale: {}; email channel {}; paid plans {}", live,
                placements.emailChannelLive() ? "enabled" : "disabled",
                payments.paidPlansEnabled() ? "enabled" : "disabled");
    }

    /** Whether the package may be listed and bought, as far as delivery goes. */
    public boolean onSale(SalesPackage salesPackage) {
        return placements.allLive(salesPackage.getSlotsPerSurface().keySet());
    }

    /** The catalogue as the pricing page shows it: gated packages left out. */
    public List<SalesPackage> onSale(List<SalesPackage> catalogue) {
        return catalogue.stream().filter(this::onSale).toList();
    }

    /**
     * Refuses checkout of a package that cannot be sold now.
     *
     * @throws BillingConflictException {@code package_unavailable} for a gated
     *         package, {@code paid_plans_disabled} for a priced package while
     *         paid plans are off
     */
    public void requireBuyable(SalesPackage salesPackage) {
        if (!onSale(salesPackage)) {
            throw new BillingConflictException(BillingConflictException.PACKAGE_UNAVAILABLE,
                    salesPackage.getName() + " is not available to buy yet.");
        }
        if (!salesPackage.isFree() && !payments.paidPlansEnabled()) {
            throw new BillingConflictException(BillingConflictException.PAID_PLANS_DISABLED,
                    "Paid plans are coming soon. Your free listing is unaffected.");
        }
    }
}
