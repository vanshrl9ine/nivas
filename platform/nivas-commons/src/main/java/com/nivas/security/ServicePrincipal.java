package com.nivas.security;

/**
 * Another Nivas service calling an {@code /internal/**} endpoint.
 *
 * <p>Kept distinct from {@link AppUserPrincipal} so a service token can never be
 * mistaken for a user: a controller asking for {@code @CurrentUser} gets null.
 */
public record ServicePrincipal(String clientId) {
}
