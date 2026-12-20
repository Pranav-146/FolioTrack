package com.foliotrack.security;

import com.foliotrack.repository.UserRepository;
import com.foliotrack.repository.UserTokenState;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.InvalidBearerTokenException;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.List;

// Runs after the JwtDecoder has verified the signature, expiry, issuer and audience, and turns the token into the
// authenticated principal. It also checks the token against the users table:
//  - the account must still exist;
//  - token_version must equal users.token_version (logout increments the column, revoking older tokens);
//  - the role claim must equal users.role.
// Any mismatch is a 401, the same as an expired token.
//
// Authorities come from the DATABASE role, not the claim. A signature already makes the claim trustworthy unless
// the signing key leaks; reading the role from the database means even then a forged "ADMIN" claim gains nothing,
// and a demoted admin loses access on their next request instead of up to 30 minutes later. The claim stays in the
// token only so clients can read the role; rejecting a mismatch (rather than quietly using the DB value) makes a
// stale or forged token fail loudly.
//
// Cost: one primary-key lookup of two columns per authenticated request. That is the price of revocation without
// sessions, and is small next to the queries the endpoints themselves run.
public class TokenStateAuthenticationConverter implements Converter<Jwt, AbstractAuthenticationToken> {

    private final UserRepository userRepository;

    public TokenStateAuthenticationConverter(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        long userId = parseUserId(jwt.getSubject());
        UserTokenState state = userRepository.findTokenStateById(userId).orElseThrow(TokenStateAuthenticationConverter::rejected);

        Object version = jwt.getClaim(TokenService.TOKEN_VERSION_CLAIM);
        if (!(version instanceof Number number) || number.longValue() != state.tokenVersion()) {
            throw rejected();
        }
        if (!state.role().name().equals(jwt.getClaimAsString(TokenService.ROLE_CLAIM))) {
            throw rejected();
        }
        // The principal's name is the subject (user id), which @CurrentUserId reads
        return new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_" + state.role().name())),
                jwt.getSubject());
    }

    private static long parseUserId(String subject) {
        try {
            return Long.parseLong(subject);
        } catch (NumberFormatException | NullPointerException e) {
            throw rejected();
        }
    }

    // ApiErrorSecurityHandler turns this into 401 "Invalid or expired access token". The specific reason (logged out,
    // role changed, account gone) is deliberately not told to the client.
    private static InvalidBearerTokenException rejected() {
        return new InvalidBearerTokenException("Token is no longer valid for this account");
    }
}
