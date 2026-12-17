package com.nivas.contracts.listing;

/**
 * Whether a listing's street address may be shown to the public.
 *
 * <p>PRIVATE (the default for owners) keeps the address line out of every public
 * payload and coarsens the map position to about a kilometre; the address is
 * shared only through a contact reveal. PUBLIC (the default for agents) shows it.
 */
public enum AddressVisibility {
    PUBLIC,
    PRIVATE
}
