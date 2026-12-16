package com.nivas.contracts.listing;

/**
 * Who is selling a listing, as buyers see it.
 *
 * <p>Derived from the seller's identity role: AGENT when the account is an
 * agent's, OWNER for everyone else. It is a label for buyers and a search
 * facet ({@code -by-owner} landings), not a permission.
 */
public enum SellerType {
    OWNER,
    AGENT
}
