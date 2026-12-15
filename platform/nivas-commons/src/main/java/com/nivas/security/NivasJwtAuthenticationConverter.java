package com.nivas.security;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

import com.nivas.contracts.identity.Role;

/**
 * Turns a validated token into the principal controllers already expect.
 *
 * <p>Services were written against {@link AppUserPrincipal} in the monolith; this
 * keeps that contract, so moving a controller into its own service did not mean
 * rewriting its signature. Nothing here touches a database: the token is the
 * whole identity, which is what makes validation local to every service.
 */
public class NivasJwtAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        String type = jwt.getClaimAsString(TokenClaims.TYPE);

        if (TokenClaims.TYPE_SERVICE.equals(type)) {
            String scopes = jwt.getClaimAsString(TokenClaims.SCOPE);
            List<SimpleGrantedAuthority> authorities = scopes == null ? List.of()
                    : Arrays.stream(scopes.split(" "))
                            .filter(scope -> !scope.isBlank())
                            .map(scope -> new SimpleGrantedAuthority("SCOPE_" + scope))
                            .toList();
            return UsernamePasswordAuthenticationToken.authenticated(
                    new ServicePrincipal(jwt.getSubject()), jwt, authorities);
        }

        Role role = Role.valueOf(jwt.getClaimAsString(TokenClaims.ROLE));
        AppUserPrincipal principal = AppUserPrincipal.fromClaims(
                UUID.fromString(jwt.getSubject()), jwt.getClaimAsString(TokenClaims.EMAIL), role);
        return UsernamePasswordAuthenticationToken.authenticated(principal, jwt, principal.getAuthorities());
    }
}
