package com.foliotrack.web;

import com.foliotrack.domain.Role;
import com.foliotrack.dto.AuthResponse;
import com.foliotrack.dto.InstrumentResponse;
import com.foliotrack.dto.LoginRequest;
import com.foliotrack.dto.PortfolioResponse;
import com.foliotrack.repository.UserRepository;
import com.foliotrack.repository.UserTokenState;
import com.foliotrack.security.AuthRateLimiter;
import com.foliotrack.service.AuthService;
import com.foliotrack.service.InstrumentService;
import com.foliotrack.service.PortfolioService;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static com.foliotrack.web.ApiErrorMatchers.apiErrorWithoutFieldErrors;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// End-to-end checks of the security filter chain with REAL signed tokens in the Authorization header,
// verified by the app's real JwtDecoder. Services are mocks: only who gets in is under test here.
// UserRepository is a mock too (from @WebLayerTest): it plays the users table that every token is checked against.
@WebLayerTest({PortfolioController.class, InstrumentController.class, AuthController.class})
class SecurityConfigTest {

    private static final String PORTFOLIO_URL = "/api/me/portfolio";
    private static final String PRICE_URL = "/api/instruments/AAPL/price";
    private static final String PRICE_BODY = "{\"price\": 230.10}";

    @Autowired
    private MockMvc mockMvc;

    // The app's own encoder (same secret as the decoder), so tokens are genuinely valid unless a test breaks them
    @Autowired
    private JwtEncoder jwtEncoder;

    @MockitoBean
    private PortfolioService portfolioService;

    @MockitoBean
    private InstrumentService instrumentService;

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private AuthRateLimiter rateLimiter;

    @Autowired
    private UserRepository userRepository;

    // The accounts the tokens below refer to, as stored in the database: id, role, token_version
    @BeforeEach
    void givenAccounts() {
        givenAccount(1L, Role.USER, 0);
        givenAccount(42L, Role.USER, 0);
        givenAccount(9L, Role.ADMIN, 0);
    }

    // ---------- 401: no valid token ----------

    @Test
    void protectedEndpointWithoutTokenIs401WithApiErrorAndBearerChallenge() throws Exception {
        mockMvc.perform(get(PORTFOLIO_URL))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PORTFOLIO_URL))
                .andExpect(jsonPath("$.message").value("Authentication required: send a valid Bearer token"))
                .andExpect(header().string(HttpHeaders.WWW_AUTHENTICATE, startsWith("Bearer")));

        verifyNoInteractions(portfolioService);
    }

    @Test
    void instrumentListWithoutTokenIs401() throws Exception {
        mockMvc.perform(get("/api/instruments"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, "/api/instruments"));

        verifyNoInteractions(instrumentService);
    }

    @Test
    void malformedTokenIs401() throws Exception {
        mockMvc.perform(get(PORTFOLIO_URL).header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PORTFOLIO_URL))
                .andExpect(jsonPath("$.message").value("Invalid or expired access token"));
    }

    // Flipping the payload to claim another user (or ADMIN) breaks the signature
    @Test
    void tamperedTokenIs401() throws Exception {
        String[] parts = token(claims -> claims.subject("1").claim("role", "USER")).split("\\.");
        String forgedPayload = base64Url("{\"sub\":\"2\",\"role\":\"ADMIN\",\"iss\":\"foliotrack\",\"exp\":"
                + Instant.now().plus(Duration.ofMinutes(10)).getEpochSecond() + "}");
        String tampered = parts[0] + "." + forgedPayload + "." + parts[2];

        mockMvc.perform(put(PRICE_URL).header(HttpHeaders.AUTHORIZATION, "Bearer " + tampered)
                        .contentType(MediaType.APPLICATION_JSON).content(PRICE_BODY))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PRICE_URL));

        verifyNoInteractions(instrumentService);
    }

    // Expired 2 minutes ago: past the decoder's 60-second clock-skew allowance
    @Test
    void expiredTokenIs401() throws Exception {
        Instant issued = Instant.now().minus(Duration.ofMinutes(32));
        String expired = token(claims -> claims.subject("1").claim("role", "USER")
                .issuedAt(issued).expiresAt(issued.plus(Duration.ofMinutes(30))));

        mockMvc.perform(withToken(get(PORTFOLIO_URL), expired))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PORTFOLIO_URL))
                .andExpect(jsonPath("$.message").value("Invalid or expired access token"));

        verifyNoInteractions(portfolioService);
    }

    @Test
    void tokenSignedWithAnotherSecretIs401() throws Exception {
        JwtEncoder attacker = new NimbusJwtEncoder(new ImmutableSecret<>(new SecretKeySpec(
                "an-attacker-chosen-secret-of-32-bytes!!".getBytes(StandardCharsets.UTF_8), "HmacSHA256")));
        String forged = encode(attacker, validClaims("1", "ADMIN").build());

        mockMvc.perform(withToken(put(PRICE_URL), forged).contentType(MediaType.APPLICATION_JSON).content(PRICE_BODY))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PRICE_URL));
    }

    @Test
    void tokenFromAnotherIssuerIs401() throws Exception {
        mockMvc.perform(withToken(get(PORTFOLIO_URL), token(claims -> claims.issuer("someone-else"))))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PORTFOLIO_URL));
    }

    // We always set exp, but the decoder must not accept a token that never expires even if one were minted
    @Test
    void tokenWithoutExpiryIs401() throws Exception {
        String noExpiry = encode(jwtEncoder, JwtClaimsSet.builder().issuer("foliotrack").audience(List.of(AUDIENCE))
                .subject("1").claim("role", "USER").claim("token_version", 0).build());

        mockMvc.perform(withToken(get(PORTFOLIO_URL), noExpiry))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PORTFOLIO_URL));
    }

    // The classic JWT attack: declare "alg": "none" and drop the signature
    @Test
    void unsignedAlgNoneTokenIs401() throws Exception {
        String unsigned = base64Url("{\"alg\":\"none\"}") + "." + base64Url("{\"sub\":\"1\",\"role\":\"ADMIN\","
                + "\"iss\":\"foliotrack\",\"exp\":" + Instant.now().plus(Duration.ofMinutes(10)).getEpochSecond() + "}")
                + ".";

        mockMvc.perform(withToken(put(PRICE_URL), unsigned).contentType(MediaType.APPLICATION_JSON).content(PRICE_BODY))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PRICE_URL));

        verifyNoInteractions(instrumentService);
    }

    @Test
    void tokenForAnotherAudienceIs401() throws Exception {
        mockMvc.perform(withToken(get(PORTFOLIO_URL), token(claims -> claims.audience(List.of("another-api")))))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PORTFOLIO_URL));

        verifyNoInteractions(portfolioService);
    }

    @Test
    void tokenWithoutAudienceIs401() throws Exception {
        mockMvc.perform(withToken(get(PORTFOLIO_URL), token(claims -> claims.claims(c -> c.remove("aud")))))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PORTFOLIO_URL));
    }

    // ---------- revocation (token_version) ----------

    // Logout increments users.token_version. The same, still unexpired, token then no longer matches.
    @Test
    void tokenIsRejectedAfterLogout() throws Exception {
        when(portfolioService.getPortfolio(42L)).thenReturn(emptyPortfolio(42L));
        String token = token(claims -> claims.subject("42"));
        mockMvc.perform(withToken(get(PORTFOLIO_URL), token)).andExpect(status().isOk());

        givenAccount(42L, Role.USER, 1);

        mockMvc.perform(withToken(get(PORTFOLIO_URL), token))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PORTFOLIO_URL))
                .andExpect(jsonPath("$.message").value("Invalid or expired access token"));
    }

    @Test
    void tokenWithoutVersionIs401() throws Exception {
        mockMvc.perform(withToken(get(PORTFOLIO_URL), token(claims -> claims.claims(c -> c.remove("token_version")))))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PORTFOLIO_URL));
    }

    @Test
    void tokenForADeletedAccountIs401() throws Exception {
        when(userRepository.findTokenStateById(42L)).thenReturn(Optional.empty());

        mockMvc.perform(withToken(get(PORTFOLIO_URL), token(claims -> claims.subject("42"))))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PORTFOLIO_URL));

        verifyNoInteractions(portfolioService);
    }

    // We only ever put a numeric user id in "sub"; anything else is refused, never looked up
    @Test
    void tokenWithANonNumericSubjectIs401() throws Exception {
        mockMvc.perform(withToken(get(PORTFOLIO_URL), token(claims -> claims.subject("admin"))))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PORTFOLIO_URL));

        verifyNoInteractions(portfolioService);
    }

    @Test
    void logoutNeedsAValidToken() throws Exception {
        mockMvc.perform(withToken(post("/api/auth/logout"), "not-a-jwt"))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, "/api/auth/logout"));

        verifyNoInteractions(authService);
    }

    @Test
    void logoutWithAValidTokenLogsThatUserOut() throws Exception {
        mockMvc.perform(withToken(post("/api/auth/logout"), token(claims -> claims.subject("42"))))
                .andExpect(status().isNoContent());

        verify(authService).logout(42L);
    }

    // ---------- role escalation ----------

    // A correctly signed token whose role claim says ADMIN for an account the database says is USER. Only a
    // leaked signing key or a since-demoted admin could produce one. The role is read from the database and the
    // mismatch rejects the token outright, so it can't even act as a USER.
    @Test
    void roleClaimThatDisagreesWithTheDatabaseIs401() throws Exception {
        String forgedAdmin = token(claims -> claims.subject("1").claim("role", "ADMIN"));

        mockMvc.perform(withToken(put(PRICE_URL), forgedAdmin).contentType(MediaType.APPLICATION_JSON).content(PRICE_BODY))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PRICE_URL));
        mockMvc.perform(withToken(get(PORTFOLIO_URL), forgedAdmin))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PORTFOLIO_URL));

        verifyNoInteractions(instrumentService, portfolioService);
    }

    // An admin demoted in the database loses admin rights immediately, not when the token expires
    @Test
    void demotedAdminsOldTokenIs401() throws Exception {
        String adminToken = token(claims -> claims.subject("9").claim("role", "ADMIN"));
        givenAccount(9L, Role.USER, 0);

        mockMvc.perform(withToken(put(PRICE_URL), adminToken).contentType(MediaType.APPLICATION_JSON).content(PRICE_BODY))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.UNAUTHORIZED, PRICE_URL));

        verifyNoInteractions(instrumentService);
    }

    // ---------- no session, no cookies (why CSRF protection can be off) ----------

    @Test
    void noSessionCookieIsIssuedOnLogin() throws Exception {
        when(authService.login(any(LoginRequest.class))).thenReturn(authResponse());

        assertNoSession(mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\": \"dana@example.com\", \"password\": \"correct-horse\"}"))
                .andExpect(status().isOk())
                .andReturn());
    }

    @Test
    void noSessionCookieIsIssuedOnAnAuthenticatedCall() throws Exception {
        when(portfolioService.getPortfolio(1L)).thenReturn(emptyPortfolio(1L));

        assertNoSession(mockMvc.perform(withToken(get(PORTFOLIO_URL), userToken()))
                .andExpect(status().isOk())
                .andReturn());
    }

    // Spring Security would normally save the request in a session before a 401, to replay it after login
    @Test
    void noSessionCookieIsIssuedOn401Or403() throws Exception {
        assertNoSession(mockMvc.perform(get(PORTFOLIO_URL))
                .andExpect(status().isUnauthorized())
                .andReturn());
        assertNoSession(mockMvc.perform(withToken(put(PRICE_URL), userToken())
                        .contentType(MediaType.APPLICATION_JSON).content(PRICE_BODY))
                .andExpect(status().isForbidden())
                .andReturn());
    }

    // ---------- valid tokens and roles ----------

    @Test
    void validUserTokenReachesTheEndpointAsThatUser() throws Exception {
        when(portfolioService.getPortfolio(42L)).thenReturn(emptyPortfolio(42L));

        mockMvc.perform(withToken(get(PORTFOLIO_URL), token(claims -> claims.subject("42").claim("role", "USER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(42));

        verify(portfolioService).getPortfolio(42L);
    }

    @Test
    void userCanListInstruments() throws Exception {
        when(instrumentService.listInstruments()).thenReturn(List.of());

        mockMvc.perform(withToken(get("/api/instruments"), userToken()))
                .andExpect(status().isOk());
    }

    @Test
    void userUpdatingAPriceIs403WithApiError() throws Exception {
        mockMvc.perform(withToken(put(PRICE_URL), userToken()).contentType(MediaType.APPLICATION_JSON).content(PRICE_BODY))
                .andExpect(apiErrorWithoutFieldErrors(HttpStatus.FORBIDDEN, PRICE_URL))
                .andExpect(jsonPath("$.message").value("You do not have permission to perform this action"));

        verifyNoInteractions(instrumentService);
    }

    // CVE-2026-59414 (Spring Boot): EndpointRequest/PathRequest matchers can miss a path with a trailing slash. This
    // app uses neither, only string patterns; these pin that a trailing slash (or a doubled one) never gets past a rule.
    @ParameterizedTest
    @ValueSource(strings = {PRICE_URL + "/", "/api/instruments/AAPL/price//", "/api/instruments/AAPL//price"})
    void userCannotUpdateAPriceThroughAnotherSpellingOfThePath(String path) throws Exception {
        MvcResult result = mockMvc.perform(withToken(put(path), userToken())
                        .contentType(MediaType.APPLICATION_JSON).content(PRICE_BODY))
                .andReturn();

        assertThat(result.getResponse().getStatus()).as(path).isIn(400, 403, 404);
        verifyNoInteractions(instrumentService);
    }

    @ParameterizedTest
    @ValueSource(strings = {PORTFOLIO_URL + "/", "/api/me//portfolio", "/api/instruments/"})
    void protectedEndpointWithATrailingOrDoubledSlashStillNeedsAToken(String path) throws Exception {
        MvcResult result = mockMvc.perform(get(path)).andReturn();

        assertThat(result.getResponse().getStatus()).as(path).isIn(400, 401);
        verifyNoInteractions(portfolioService, instrumentService);
    }

    @Test
    void adminCanUpdateAPrice() throws Exception {
        when(instrumentService.updatePrice("AAPL", new BigDecimal("230.10")))
                .thenReturn(new InstrumentResponse("AAPL", "Apple Inc.", new BigDecimal("230.10"), Instant.now()));

        mockMvc.perform(withToken(put(PRICE_URL), token(claims -> claims.subject("9").claim("role", "ADMIN")))
                        .contentType(MediaType.APPLICATION_JSON).content(PRICE_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.currentPrice").value(230.10));
    }

    // ---------- public endpoints ----------

    @Test
    void loginIsPublic() throws Exception {
        when(authService.login(any(LoginRequest.class))).thenReturn(authResponse());

        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\": \"dana@example.com\", \"password\": \"correct-horse\"}"))
                .andExpect(status().isOk());
    }

    // A client may still hold an expired token when it logs in again. It must reach login, not get a 401.
    @Test
    void staleTokenOnLoginIsIgnored() throws Exception {
        when(authService.login(any(LoginRequest.class))).thenReturn(authResponse());

        mockMvc.perform(post("/api/auth/login").header(HttpHeaders.AUTHORIZATION, "Bearer expired.or.garbage")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\": \"dana@example.com\", \"password\": \"correct-horse\"}"))
                .andExpect(status().isOk());
    }

    // Swagger UI, the OpenAPI docs and health aren't part of this web slice, so they answer 404 here.
    // The point is that security lets them through (no 401) for an anonymous caller.
    @ParameterizedTest
    @ValueSource(strings = {"/swagger-ui.html", "/swagger-ui/index.html", "/v3/api-docs", "/actuator/health"})
    void docsAndHealthAreNotBlockedBySecurity(String path) throws Exception {
        mockMvc.perform(get(path))
                .andExpect(status().is(not(HttpStatus.UNAUTHORIZED.value())))
                .andExpect(status().is(not(HttpStatus.FORBIDDEN.value())));
    }

    // ---------- helpers ----------

    private static final String AUDIENCE = "foliotrack-api";

    private void givenAccount(long id, Role role, int tokenVersion) {
        when(userRepository.findTokenStateById(id)).thenReturn(Optional.of(new UserTokenState(tokenVersion, role)));
    }

    private static void assertNoSession(MvcResult result) {
        assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();
        assertThat(result.getRequest().getSession(false)).isNull();
    }

    private static JwtClaimsSet.Builder validClaims(String subject, String role) {
        Instant now = Instant.now();
        return JwtClaimsSet.builder().issuer("foliotrack").audience(List.of(AUDIENCE)).subject(subject)
                .claim("role", role).claim("token_version", 0)
                .issuedAt(now).expiresAt(now.plus(Duration.ofMinutes(30)));
    }

    private String token(Consumer<JwtClaimsSet.Builder> customizer) {
        JwtClaimsSet.Builder claims = validClaims("1", "USER");
        customizer.accept(claims);
        return encode(jwtEncoder, claims.build());
    }

    private String userToken() {
        return token(claims -> claims.subject("1").claim("role", "USER"));
    }

    private static String encode(JwtEncoder encoder, JwtClaimsSet claims) {
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }

    private static MockHttpServletRequestBuilder withToken(MockHttpServletRequestBuilder request, String token) {
        return request.header(HttpHeaders.AUTHORIZATION, "Bearer " + token);
    }

    private static String base64Url(String json) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    private static PortfolioResponse emptyPortfolio(long userId) {
        BigDecimal zero = new BigDecimal("0.00");
        return new PortfolioResponse(userId, "Dana Lee", new BigDecimal("100000.00"), List.of(), zero, zero, zero,
                new BigDecimal("100000.00"), zero, new BigDecimal("100.00"));
    }

    private static AuthResponse authResponse() {
        return new AuthResponse("signed.jwt.token", "Bearer", Instant.now().plus(Duration.ofMinutes(30)),
                new AuthResponse.UserInfo(7L, "Dana Lee", "dana@example.com", Role.USER));
    }
}
