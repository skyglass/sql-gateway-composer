package net.skycomposer.sgc.identity.keycloak;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.Map;
import java.util.Set;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLContext;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.PlainJWT;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import net.skycomposer.sgc.identity.spi.IdentityProvider;
import net.skycomposer.sgc.identity.spi.ClientAccount;
import net.skycomposer.sgc.identity.spi.IdentityProviderSettings;
import net.skycomposer.sgc.identity.spi.IdentityProviderUnavailableException;
import net.skycomposer.sgc.identity.spi.IssuedToken;
import net.skycomposer.sgc.identity.spi.RefreshToken;
import net.skycomposer.sgc.identity.spi.RefreshedToken;
import net.skycomposer.sgc.identity.spi.TokenKind;
import net.skycomposer.sgc.identity.spi.TokenRefusedException;

/** The Keycloak provider on a scripted realm: its keys, its token endpoint, and every refusal. */
class KeycloakIdentityProviderTest {
    private static final String ISSUER = "https://keycloak:8443/realms/sgc";
    private static final Instant NOW = Instant.parse("2026-12-10T12:00:00Z");

    private final RSAKey key = generate("key-1");
    private final ECKey ecKey = generateEc("ec-1");
    private final AtomicInteger keyFetches = new AtomicInteger();
    private final AtomicReference<String> dpop = new AtomicReference<>();
    private final AtomicReference<String> form = new AtomicReference<>();
    private volatile int tokenStatus = 200;
    private volatile String keysBody;
    private volatile String tokenBody;
    private volatile String usersBody = "[]";
    private volatile String rolesBody = "[]";
    private volatile int usersStatus = 200;
    private final AtomicInteger adminTokens = new AtomicInteger();
    private HttpServer realm;
    private IdentityProvider provider;

    @BeforeEach
    void start() throws IOException, NoSuchAlgorithmException {
        this.realm = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        this.realm.createContext("/realms/sgc/protocol/openid-connect/certs", exchange -> {
            this.keyFetches.incrementAndGet();
            answer(exchange, 200, this.keysBody);
        });
        this.realm.createContext("/admin/realms/sgc/users", exchange -> answer(exchange,
                exchange.getRequestURI().getPath().endsWith("/role-mappings/realm/composite") ? 200 : this.usersStatus,
                exchange.getRequestURI().getPath().endsWith("/role-mappings/realm/composite") ? this.rolesBody
                        : this.usersBody));
        this.realm.createContext("/realms/sgc/protocol/openid-connect/token", exchange -> {
            if (exchange.getRequestHeaders().getFirst("DPoP") == null) {
                this.adminTokens.incrementAndGet();
            }
            this.dpop.set(exchange.getRequestHeaders().getFirst("DPoP"));
            this.form.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            answer(exchange, this.tokenStatus, this.tokenBody);
        });
        this.keysBody = new JWKSet(List.of(this.key.toPublicJWK(), this.ecKey.toPublicJWK())).toString();
        this.tokenBody = "{\"access_token\":\"" + token(this.key, ISSUER, "feed-subject", NOW.plusSeconds(300))
                + "\"}";
        this.realm.start();
        this.provider = new KeycloakIdentityProviderPlugin().open(new IdentityProviderSettings(ISSUER,
                URI.create("http://localhost:" + this.realm.getAddress().getPort() + "/realms/sgc"),
                SSLContext.getDefault(), "sgc-database", Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    private IdentityProvider withAdmission() {
        return new KeycloakIdentityProvider(ISSUER, URI.create("http://localhost:" + this.realm.getAddress().getPort()
                + "/realms/sgc"), sslContext(), "sgc-database", Clock.fixed(NOW, ZoneOffset.UTC),
                new IdentityProviderSettings.AdmissionClient("sgc-gateway-admission", () -> "admission-secret"));
    }

    private static SSLContext sslContext() {
        try {
            return SSLContext.getDefault();
        } catch (final NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    // [utest -> dsn~postgresql-authorizes-keycloak-admits~1]
    @Test
    void looksAnAccountUpWithItsRealmRolesAndKeepsTheAdmissionToken() throws Exception {
        this.tokenBody = "{\"access_token\":\"admin\",\"expires_in\":300}";
        this.usersBody = "[{\"id\":\"u1\",\"username\":\"ben\",\"enabled\":true},{\"id\":\"u2\",\"username\":\"benny\"}]";
        this.rolesBody = "[{\"name\":\"sgc-gateway-client\"},{\"name\":\"offline_access\"}]";
        final IdentityProvider admitting = withAdmission();
        assertThat(admitting.account("ben")).contains(new ClientAccount("ben", true,
                Set.of("sgc-gateway-client", "offline_access")));
        assertThat(admitting.account("ben")).isPresent();
        assertThat(this.adminTokens).hasValue(1);
        assertThat(this.form.get()).contains("client_id=sgc-gateway-admission", "client_secret=admission-secret");
        this.usersBody = "[]";
        assertThat(admitting.account("nobody")).isEmpty();
    }

    @Test
    void namesTheLookupItCannotDo() {
        assertThatThrownBy(() -> this.provider.account("ben")).isInstanceOf(IdentityProviderUnavailableException.class)
                .hasMessageStartingWith("E-IDP-10").hasMessageContaining("No client to look accounts up with");
        this.tokenBody = "{\"access_token\":\"admin\",\"expires_in\":300}";
        this.usersStatus = 403;
        assertThatThrownBy(() -> withAdmission().account("ben")).hasMessageStartingWith("E-IDP-10")
                .hasMessageContaining("403");
        this.usersStatus = 200;
        this.usersBody = "not json";
        assertThatThrownBy(() -> withAdmission().account("ben")).hasMessageStartingWith("E-IDP-11");
        this.tokenStatus = 401;
        assertThatThrownBy(() -> withAdmission().account("ben")).hasMessageContaining("refused the admission client");
        this.tokenStatus = 200;
        this.tokenBody = "{}";
        assertThatThrownBy(() -> withAdmission().account("ben")).hasMessageContaining("token answer cannot be read");
        this.realm.stop(0);
        assertThatThrownBy(() -> withAdmission().account("ben")).hasMessageContaining("cannot be asked");
    }

    @Test
    void passesTheRealmRolesOfAToken() throws Exception {
        final SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("key-1").build(),
                new JWTClaimsSet.Builder().issuer(ISSUER).subject("feed-subject").expirationTime(Date.from(NOW
                        .plusSeconds(60))).claim("realm_access", Map.of("roles", List.of("sgc-gateway-client")))
                        .build());
        jwt.sign(new RSASSASigner(this.key));
        assertThat(this.provider.validate(jwt.serialize()).roles()).containsExactly("sgc-gateway-client");
        assertThat(this.provider.validate(token(this.key, ISSUER, "s", NOW.plusSeconds(60))).roles()).isEmpty();
    }

    @AfterEach
    void stop() {
        this.realm.stop(0);
    }

    // [utest -> dsn~pluggable-openid-provider~1]
    @Test
    void acceptsATokenOfTheRealmAndCachesItsKeys() throws TokenRefusedException {
        final String token = token(this.key, ISSUER, "bank-subject", NOW.plusSeconds(60));
        assertThat(this.provider.validate(token).subject()).isEqualTo("bank-subject");
        assertThat(this.provider.validate(token).expiry()).isEqualTo(NOW.plusSeconds(60));
        assertThat(this.keyFetches).hasValue(1);
        assertThat(new KeycloakIdentityProviderPlugin().name()).isEqualTo("keycloak");
    }

    @Test
    void refusesAnExpiredTokenAndNamesItsSubjectForTheLog() {
        assertThatThrownBy(() -> this.provider.validate(token(this.key, ISSUER, "bank-subject", NOW.minusSeconds(1))))
                .isInstanceOf(TokenRefusedException.class).hasMessageStartingWith("E-IDP-3")
                .hasMessageContaining("bank-subject");
    }

    @Test
    void refusesATokenOfAnotherIssuer() {
        assertThatThrownBy(() -> this.provider.validate(token(this.key, "https://elsewhere/realms/sgc", "s",
                NOW.plusSeconds(60)))).isInstanceOf(TokenRefusedException.class).hasMessageStartingWith("E-IDP-2");
    }

    @Test
    void refusesATokenSignedWithAnotherKeyUnderTheRealmsKeyId() {
        assertThatThrownBy(() -> this.provider.validate(token(generate("key-1"), ISSUER, "s", NOW.plusSeconds(60))))
                .isInstanceOf(TokenRefusedException.class).hasMessageStartingWith("E-IDP-6")
                .hasMessageContaining("signature is wrong");
    }

    @Test
    void refusesAnUnknownKeyIdAndAsksTheRealmAgainAtMostEveryTenSeconds() {
        final String foreign = token(generate("key-2"), ISSUER, "s", NOW.plusSeconds(60));
        assertThatThrownBy(() -> this.provider.validate(foreign)).hasMessageContaining("no key with the token's key ID");
        assertThatThrownBy(() -> this.provider.validate(foreign)).isInstanceOf(TokenRefusedException.class);
        assertThat(this.keyFetches).hasValue(1);
    }

    @Test
    void refusesAPasswordThatIsNoToken() {
        assertThatThrownBy(() -> this.provider.validate("secret")).isInstanceOf(TokenRefusedException.class)
                .hasMessageStartingWith("E-IDP-1").hasMessageContaining("no signed access token");
    }

    // [utest -> dsn~pluggable-openid-provider~1]
    @Test
    void getsTheClientsTokenWithTheDatabaseScopeAndADpopProof() throws Exception {
        final IssuedToken issued = this.provider.tokenFor("payments_feed", "s3cret&more");
        assertThat(issued.subject()).isEqualTo("feed-subject");
        assertThat(issued.expiry()).isEqualTo(NOW.plusSeconds(300));
        assertThat(this.form.get()).contains("grant_type=client_credentials", "client_id=payments_feed",
                "client_secret=s3cret%26more", "scope=sgc-database");
        final SignedJWT proof = SignedJWT.parse(this.dpop.get());
        assertThat(proof.getHeader().getType().getType()).isEqualTo("dpop+jwt");
        assertThat(proof.getJWTClaimsSet().getStringClaim("htm")).isEqualTo("POST");
        assertThat(proof.getJWTClaimsSet().getStringClaim("htu")).endsWith("/protocol/openid-connect/token");
    }

    // [utest -> dsn~identity-provider-classifies-a-token~1]
    @Test
    void tellsARefreshTokenAnOfflineTokenAndABoundOneFromAnAccessToken() {
        assertThat(this.provider.kind(refreshToken("Refresh", null))).isEqualTo(TokenKind.REFRESH_TOKEN);
        assertThat(this.provider.kind(refreshToken("Offline", null))).isEqualTo(TokenKind.REFRESH_TOKEN);
        assertThat(this.provider.kind(refreshToken("Refresh", Map.of("jkt", "thumbprint"))))
                .isEqualTo(TokenKind.BOUND_REFRESH_TOKEN);
        assertThat(this.provider.kind(token(this.key, ISSUER, "s", NOW.plusSeconds(60))))
                .isEqualTo(TokenKind.ACCESS_TOKEN);
        assertThat(this.provider.kind("a-database-password")).isEqualTo(TokenKind.ACCESS_TOKEN);
    }

    // [utest -> dsn~identity-provider-classifies-a-token~1]
    @Test
    void exchangesARefreshTokenForItsClientAndKeepsTheNewestRefreshToken() throws Exception {
        final String first = refreshToken("Refresh", null);
        this.tokenBody = "{\"access_token\":\"" + token(this.key, ISSUER, "aria-subject", NOW.plusSeconds(300))
                + "\",\"refresh_token\":\"next-refresh\"}";
        final RefreshedToken refreshed = this.provider.refresh(RefreshToken.of(first));
        assertThat(refreshed.issued().subject()).isEqualTo("aria-subject");
        assertThat(refreshed.refreshToken().value()).isEqualTo("next-refresh");
        assertThat(this.form.get()).contains("grant_type=refresh_token", "client_id=sgc-console",
                "refresh_token=" + first);
        assertThat(this.dpop.get()).isNull();
        this.tokenBody = "{\"access_token\":\"" + token(this.key, ISSUER, "aria-subject", NOW.plusSeconds(300))
                + "\"}";
        assertThat(this.provider.refresh(RefreshToken.of(first)).refreshToken().value()).isEqualTo(first);
    }

    @Test
    void refusesARefreshTokenTheRealmRefusesOrThatNamesNoClient() {
        this.tokenStatus = 400;
        assertThatThrownBy(() -> this.provider.refresh(RefreshToken.of(refreshToken("Refresh", null))))
                .isInstanceOf(TokenRefusedException.class).hasMessageStartingWith("E-IDP-13")
                .hasMessageContaining("sgc-console").hasMessageContaining("400");
        assertThatThrownBy(() -> this.provider.refresh(RefreshToken.of("not-a-token")))
                .isInstanceOf(TokenRefusedException.class).hasMessageStartingWith("E-IDP-14");
        final String withoutClient = new PlainJWT(new JWTClaimsSet.Builder().claim("typ", "Refresh").build())
                .serialize();
        assertThatThrownBy(() -> this.provider.refresh(RefreshToken.of(withoutClient)))
                .isInstanceOf(TokenRefusedException.class).hasMessageStartingWith("E-IDP-14");
    }

    /** A refresh token as Keycloak issues it, whose signature only Keycloak checks. */
    private static String refreshToken(final String type, final Map<String, Object> confirmation) {
        final JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().issuer(ISSUER).subject("aria-subject")
                .claim("typ", type).claim("azp", "sgc-console");
        if (confirmation != null) {
            claims.claim("cnf", confirmation);
        }
        return new PlainJWT(claims.build()).serialize();
    }

    @Test
    void refusesAClientTheRealmRefuses() {
        this.tokenStatus = 401;
        assertThatThrownBy(() -> this.provider.tokenFor("payments_feed", "wrong"))
                .isInstanceOf(TokenRefusedException.class).hasMessageStartingWith("E-IDP-4")
                .hasMessageContaining("401");
    }

    @Test
    void namesTheRealmWhenItCannotBeReached() {
        this.realm.stop(0);
        assertThatThrownBy(() -> this.provider.tokenFor("payments_feed", "s"))
                .isInstanceOf(TokenRefusedException.class).hasMessageStartingWith("E-IDP-5")
                .hasMessageContaining("cannot be asked");
    }

    @Test
    void acceptsATokenSignedWithAnEllipticCurveKeyOfTheRealm() throws Exception {
        final SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID("ec-1").build(),
                new JWTClaimsSet.Builder().issuer(ISSUER).subject("ec-subject").expirationTime(Date.from(NOW
                        .plusSeconds(60))).build());
        jwt.sign(new ECDSASigner(this.ecKey));
        assertThat(this.provider.validate(jwt.serialize()).subject()).isEqualTo("ec-subject");
    }

    @Test
    void namesTheRealmWhenItsKeysCannotBeRead() {
        this.keysBody = "not json";
        assertThatThrownBy(() -> this.provider.validate(token(this.key, ISSUER, "s", NOW.plusSeconds(60))))
                .isInstanceOf(TokenRefusedException.class).hasMessageStartingWith("E-IDP-5");
    }

    @Test
    void namesTheRealmWhenItsTokenAnswerCannotBeRead() {
        this.tokenBody = "{\"access_token\":\"not-a-token\"}";
        assertThatThrownBy(() -> this.provider.tokenFor("payments_feed", "s"))
                .isInstanceOf(TokenRefusedException.class).hasMessageStartingWith("E-IDP-5");
    }

    private static ECKey generateEc(final String keyId) {
        try {
            return new ECKeyGenerator(Curve.P_256).keyID(keyId).generate();
        } catch (final JOSEException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void answer(final HttpExchange exchange, final int status, final String body) throws IOException {
        final byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static RSAKey generate(final String keyId) {
        try {
            return new RSAKeyGenerator(2048).keyID(keyId).generate();
        } catch (final JOSEException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static String token(final RSAKey signer, final String issuer, final String subject, final Instant expiry) {
        try {
            final SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signer.getKeyID())
                    .build(), new JWTClaimsSet.Builder().issuer(issuer).subject(subject)
                            .expirationTime(Date.from(expiry)).build());
            jwt.sign(new RSASSASigner(signer));
            return jwt.serialize();
        } catch (final JOSEException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
