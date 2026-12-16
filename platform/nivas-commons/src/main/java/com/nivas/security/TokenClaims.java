package com.nivas.security;

/**
 * Claim names and token types shared by the issuer and every validator.
 *
 * <p>The {@code typ} claim is what stops a month-long refresh token from being
 * replayed as an access token. Three kinds exist and validators accept only the
 * two that may call an API.
 */
public final class TokenClaims {

    public static final String TYPE = "typ";
    public static final String ROLE = "role";
    public static final String EMAIL = "email";
    public static final String SCOPE = "scope";

    /** A signed-in person. Carries {@link #ROLE} and {@link #EMAIL}. */
    public static final String TYPE_ACCESS = "access";
    /** Only ever accepted by identity-service's refresh endpoint. */
    public static final String TYPE_REFRESH = "refresh";
    /** Another Nivas service, via client_credentials. Carries {@link #SCOPE}. */
    public static final String TYPE_SERVICE = "service";

    /** The scope every {@code /internal/**} endpoint requires. */
    public static final String SCOPE_INTERNAL = "internal";
    public static final String AUTHORITY_INTERNAL = "SCOPE_" + SCOPE_INTERNAL;

    private TokenClaims() {
    }
}
