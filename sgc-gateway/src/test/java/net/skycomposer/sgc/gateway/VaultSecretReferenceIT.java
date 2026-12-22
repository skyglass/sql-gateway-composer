package net.skycomposer.sgc.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler;

import net.skycomposer.sgc.testsupport.Canary;
import net.skycomposer.sgc.testsupport.VaultFixture;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Vault secret references against a real Vault (ADR-137): the gateway logs in with an AppRole whose secret ID is a
 * file, reads a field again for each use, is refused a path outside its policy, keeps the value read last while Vault
 * is down, reports a reference it never read, and renews its token or logs in again with a rotated secret ID. It starts
 * a Vault container of its own, so it is tagged {@code Slow} and {@code ReverseProxy} (ADR-35).
 */
@Tag("Slow")
@Tag("ReverseProxy")
class VaultSecretReferenceIT {
    private static final String FIRST = Canary.VALUE + "-first";
    private static final String ROTATED = Canary.VALUE + "-rotated";
    private static final String THIRD = Canary.VALUE + "-third";
    private static final SecretReference PASSWORD = SecretReference
            .parse("vault:secret/sgc-gateway/configuration-database#password");

    private final SimpleAsyncTaskScheduler scheduler = new SimpleAsyncTaskScheduler();
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final BackgroundWork background = new BackgroundWork(scheduler, Runnable::run,
            new BackgroundJobs(Clock.systemUTC(), metrics));

    @AfterEach
    void stopTheScheduler() {
        scheduler.close();
    }

    // [itest -> dsn~secrets-from-vault~1]
    @Test
    void readsARotatedFieldWithTheAppRoleAndKeepsTheLastValueWhileVaultIsDown(@TempDir final Path folder) {
        try (Canary canary = Canary.watch(); VaultFixture vault = VaultFixture.start(folder, "sgc-gateway", Map.of())) {
            vault.put("sgc-gateway/configuration-database", Map.of("password", FIRST));
            final VaultSecretStore store = store(vault);
            final String first = store.read(PASSWORD).use(String::new);
            vault.put("sgc-gateway/configuration-database", Map.of("password", ROTATED));
            final String rotated = store.read(PASSWORD).use(String::new);
            final SecretReference forbidden = SecretReference.parse("vault:secret/other/database#password");
            final Throwable refused = catchThrowable(() -> store.read(forbidden));
            vault.stop();
            final SecretReference neverRead = SecretReference.parse("vault:secret/sgc-gateway/journal#key");
            final Throwable down = catchThrowable(() -> store.read(neverRead));
            assertThat(first).isEqualTo(FIRST);
            assertThat(rotated).isEqualTo(ROTATED);
            assertThat(refused).hasMessageStartingWith("E-SGC-16");
            assertThat(store.read(PASSWORD).<String>use(String::new)).as("the value read last stays in use")
                    .isEqualTo(ROTATED);
            assertThat(down).hasMessageStartingWith("E-SGC-16");
            assertThat(store.unreadable()).containsExactly("vault:secret/other/database#password",
                    "vault:secret/sgc-gateway/journal#key");
            canary.assertAbsent(refused, down, store.unreadable(), SecretStoreConfiguration.health(store).getDetails(),
                    metrics.getMetersAsString());
        }
    }

    // A token that lives 10 s, at most 20 s: the session renews it, and logs in again with the secret ID file, which
    // the operator rotated meanwhile and whose old secret ID Vault no longer knows.
    // [itest -> dsn~secrets-from-vault~1]
    @Test
    void renewsTheTokenAndLogsInAgainWithARotatedSecretId(@TempDir final Path folder) {
        try (VaultFixture vault = VaultFixture.start(folder, "sgc-gateway",
                Map.of("token_ttl", "10s", "token_max_ttl", "20s"));
                VaultSecretStore store = store(vault)) {
            vault.put("sgc-gateway/configuration-database", Map.of("password", FIRST));
            final String first = store.read(PASSWORD).use(String::new);
            final String firstSecretId = readSecretId(vault);
            vault.writeSecretIdFile(vault.newSecretId());
            vault.destroySecretId(firstSecretId);
            vault.put("sgc-gateway/configuration-database", Map.of("password", ROTATED));
            final List<String> reads = new ArrayList<>();
            Awaitility.await().atMost(Duration.ofSeconds(40)).pollInterval(Duration.ofSeconds(2)).until(() -> {
                reads.add(store.read(PASSWORD).use(String::new));
                return reads.size() >= 13;
            });
            // The store would hide a failed read behind the value read last, so a new value proves a live read.
            vault.put("sgc-gateway/configuration-database", Map.of("password", THIRD));
            assertThat(first).isEqualTo(FIRST);
            assertThat(reads).containsOnly(ROTATED);
            assertThat(store.read(PASSWORD).<String>use(String::new))
                    .as("a read beyond the token's longest life logs in again").isEqualTo(THIRD);
            assertThat(store.unreadable()).isEmpty();
        }
    }

    private VaultSecretStore store(final VaultFixture vault) {
        return new SecretStoreConfiguration().secretStore(new MockEnvironment()
                .withProperty("sgc.gateway.vault.uri", vault.uri())
                .withProperty("sgc.gateway.vault.app-role.role-id", vault.roleId())
                .withProperty("sgc.gateway.vault.app-role.secret-id-file", vault.secretIdFile().toString()),
                background, metrics);
    }

    private static String readSecretId(final VaultFixture vault) {
        try {
            return Files.readString(vault.secretIdFile());
        } catch (final IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }
}
