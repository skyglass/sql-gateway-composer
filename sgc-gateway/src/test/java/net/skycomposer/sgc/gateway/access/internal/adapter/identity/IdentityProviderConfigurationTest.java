package net.skycomposer.sgc.gateway.access.internal.adapter.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.lang.reflect.Method;
import java.util.List;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import net.skycomposer.sgc.database.spi.PasswordAdmission;
import net.skycomposer.sgc.gateway.access.domain.ClientAdmission;
import net.skycomposer.sgc.identity.spi.IdentityProviderUnavailableException;
import net.skycomposer.sgc.gateway.SecretStore;
import net.skycomposer.sgc.identity.spi.IdentityProvider;
import net.skycomposer.sgc.identity.spi.IdentityProviderPlugin;
import net.skycomposer.sgc.identity.spi.IdentityProviderSettings;
import net.skycomposer.sgc.identity.spi.IssuedToken;
import net.skycomposer.sgc.identity.spi.RefreshToken;
import net.skycomposer.sgc.identity.spi.RefreshedToken;
import net.skycomposer.sgc.identity.spi.TokenKind;
import net.skycomposer.sgc.identity.spi.TokenRefusedException;
import net.skycomposer.sgc.identity.spi.ValidatedToken;
import net.skycomposer.sgc.identity.spi.AccessToken;

class IdentityProviderConfigurationTest {
    private static final Instant EXPIRY = Instant.parse("2026-12-10T12:05:00Z");
    private static final IdentityProviderSettings SETTINGS = new IdentityProviderSettings("https://realm", URI.create(
            "https://realm"), null, "sgc-database", Clock.systemUTC());

    private final IdentityProvider plugged = mock(IdentityProvider.class);
    private final IdentityProviderPlugin plugin = new IdentityProviderPlugin() {
        @Override
        public String name() {
            return "keycloak";
        }

        @Override
        public IdentityProvider open(final IdentityProviderSettings settings) {
            return IdentityProviderConfigurationTest.this.plugged;
        }
    };

    // [utest -> dsn~pluggable-openid-provider~1]
    @Test
    void usesThePluginTheSettingNamesForTheRealmOfTheIssuer() throws TokenRefusedException {
        final var provider = IdentityProviderConfiguration.open("keycloak", "https://realm", List.of(this.plugin),
                () -> SETTINGS);
        when(this.plugged.validate("token")).thenReturn(new ValidatedToken("subject", EXPIRY));
        when(this.plugged.tokenFor("payments_feed", "secret"))
                .thenReturn(new IssuedToken(AccessToken.of("token"), "subject", EXPIRY));
        assertThat(provider.validate("token").subject()).isEqualTo("subject");
        assertThat(provider.tokenFor("payments_feed", "secret").subject()).isEqualTo("subject");
        assertThat(provider.health().getStatus()).isEqualTo(Status.UP);
        assertThat(provider.health().getDetails()).containsEntry("available", true);
    }

    // [utest -> dsn~identity-provider-classifies-a-token~1]
    @Test
    void passesTheTokenKindAndTheRefreshGrantOnToThePlugin() throws TokenRefusedException {
        final var provider = IdentityProviderConfiguration.open("keycloak", "https://realm", List.of(this.plugin),
                () -> SETTINGS);
        final RefreshToken refreshToken = RefreshToken.of("refresh");
        final RefreshedToken refreshed = new RefreshedToken(new IssuedToken(AccessToken.of("token"), "aria", EXPIRY),
                refreshToken);
        when(this.plugged.kind("refresh")).thenReturn(TokenKind.REFRESH_TOKEN);
        when(this.plugged.refresh(refreshToken)).thenReturn(refreshed);
        assertThat(provider.kind("refresh")).isEqualTo(TokenKind.REFRESH_TOKEN);
        assertThat(provider.refresh(refreshToken)).isSameAs(refreshed);
        final var unconfigured = IdentityProviderConfiguration.open("keycloak", "", List.of(this.plugin),
                () -> SETTINGS);
        assertThat(unconfigured.kind("refresh")).isEqualTo(TokenKind.ACCESS_TOKEN);
        assertThatThrownBy(() -> unconfigured.refresh(refreshToken)).isInstanceOf(TokenRefusedException.class)
                .hasMessageStartingWith("E-SGC-39");
    }

    /** A method the SPI adds with a default would otherwise answer for every plugin, never reaching the plugin. */
    @Test
    void passesEveryMethodOfTheIdentityProviderOn() {
        for (final Method method : IdentityProvider.class.getMethods()) {
            assertThat(declares(method)).as(method.getName()).isTrue();
        }
    }

    private static boolean declares(final Method method) {
        try {
            IdentityProviderConfiguration.TokenLoginProvider.class.getDeclaredMethod(method.getName(),
                    method.getParameterTypes());
            return true;
        } catch (final NoSuchMethodException _) {
            return false;
        }
    }

    // [utest -> dsn~pluggable-openid-provider~1]
    @Test
    void refusesEveryTokenLoginAndReportsWhyWhenNoIssuerIsSet() {
        final var provider = IdentityProviderConfiguration.open("keycloak", "", List.of(this.plugin), () -> SETTINGS);
        final Health health = provider.health();
        assertThat(health.getStatus()).isEqualTo(Status.UP);
        assertThat(health.getDetails()).containsEntry("available", false);
        assertThat((String) health.getDetails().get("reason")).startsWith("E-SGC-39")
                .contains("sgc.gateway.identity.issuer is not set").contains("database password");
        assertThatThrownBy(() -> provider.validate("token")).isInstanceOf(TokenRefusedException.class)
                .hasMessageStartingWith("E-SGC-39");
        assertThatThrownBy(() -> provider.tokenFor("payments_feed", "secret"))
                .isInstanceOf(TokenRefusedException.class).hasMessageStartingWith("E-SGC-39");
    }

    @Test
    void namesTheMissingPluginWhenNoneOnTheClassPathHasItsName() {
        final var provider = IdentityProviderConfiguration.open("other", "https://realm", List.of(this.plugin),
                () -> SETTINGS);
        assertThat((String) provider.health().getDetails().get("reason"))
                .contains("no identity provider plugin named other");
    }

    @Test
    void opensTheKeycloakPluginOfTheClassPathFromTheSettings() {
        final IdentityProviderConfiguration configuration = new IdentityProviderConfiguration();
        final var provider = configuration.tokenLoginProvider("keycloak", "https://keycloak/realms/sgc", "", "",
                "sgc-database", "sgc-gateway-admission", "env:SGC_GATEWAY_ADMISSION_SECRET", mock(SecretStore.class));
        assertThat(provider.health().getDetails()).containsEntry("available", true);
        assertThat(configuration.repeatedRefusalAlerterUseCase(new SimpleMeterRegistry())).isNotNull();
        final var authorizer = configuration.clientAuthorizerUseCase(provider, "role");
        assertThat(authorizer.admission()).isEqualTo(ClientAdmission.ROLE);
        assertThat(configuration.tokenLoginsHealthIndicator(provider, authorizer).health(true).getDetails())
                .containsEntry("admission", "role");
    }

    // [utest -> dsn~postgresql-authorizes-keycloak-admits~1]
    @Test
    void admitsEveryPasswordLoginWithoutAnIdentityProvider() {
        final IdentityProviderConfiguration configuration = new IdentityProviderConfiguration();
        final var provider = configuration.tokenLoginProvider("keycloak", "", "", "", "sgc-database", "", "",
                mock(SecretStore.class));
        final var authorizer = configuration.clientAuthorizerUseCase(provider, "role");
        assertThat(authorizer.admission()).isEqualTo(ClientAdmission.NONE);
        assertThat(authorizer.admitPasswordLogin("ben")).isInstanceOf(PasswordAdmission.Admitted.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> provider.account("ben"))
                .isInstanceOf(IdentityProviderUnavailableException.class).hasMessageContaining("E-SGC-39");
    }
}
