package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

import org.junit.jupiter.api.Test;
import org.testcontainers.postgresql.PostgreSQLContainer;

import net.skycomposer.sgc.database.spi.CaptureReadiness;
import net.skycomposer.sgc.database.spi.CaptureReadiness.CaptureProblemKind;
import net.skycomposer.sgc.database.spi.JdbcProviderSession;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader;
import net.skycomposer.sgc.database.spi.OwnCommitMarker;
import net.skycomposer.sgc.database.spi.ProviderEndpoint;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.testsupport.ChangeCaptureCompatibilityKit;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;

/**
 * The PostgreSQL plugin's change capture passes the compatibility kit on the shared test database (ADR-213), which runs
 * with {@code wal_level=logical} and a bounded slot: the container's superuser captures and marks the gateway's
 * commits, and its DBA, who is no superuser, owns the test's schema and writes it directly.
 */
class PostgresqlChangeCaptureIT extends ChangeCaptureCompatibilityKit {
    private final PostgresqlLogApplier.Connector superuser = (endpoint, login) -> new PostgresqlLogApplier.Connected(
            superuserConnection(), () -> {
                // nothing else to release
            });
    @Override
    protected NativeTransactionLogReader reader() {
        return new PostgresqlNativeTransactionLogReader(this.superuser);
    }

    @Override
    protected OwnCommitMarker marker() {
        return new PostgresqlOwnCommitMarker();
    }

    @Override
    protected CaptureReadiness readiness() {
        return new PostgresqlCaptureReadiness(this.superuser);
    }

    @Override
    protected ProviderEndpoint endpoint() {
        return null;
    }

    @Override
    protected LoginCredentials captureLogin() {
        return new LoginCredentials.Password(SharedTestDatabase.container().getUsername(), new char[0]);
    }

    @Override
    protected ProviderSession newAdministrator() {
        return newDirectWriter();
    }

    @Override
    protected ProviderSession newDirectWriter() {
        try {
            return new JdbcProviderSession(SharedTestDatabase.asDba());
        } catch (final SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }

    @Override
    protected ProviderSession newGatewayWriter() {
        return new JdbcProviderSession(superuserConnection());
    }

    // [itest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void aMarkIsHeldByOneSessionAtATime() throws ProviderException {
        final ProviderSession first = gatewayWriter();
        marker().mark(first, "sgc_kit_single");
        try (ProviderSession second = newGatewayWriter()) {
            final ProviderException refusal = catchThrowableOfType(ProviderException.class,
                    () -> marker().mark(second, "sgc_kit_single"));
            assertThat(refusal.sqlState()).isEqualTo("55006");
        } finally {
            marker().unmark(first);
            update(gatewayWriter(), "SELECT pg_replication_origin_drop('sgc_kit_single')");
        }
    }

    // [itest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void aPublishedTableWithoutAKeyRefusesUpdatesAndTheReadinessNamesIt() throws ProviderException {
        update(administrator(), "CREATE TABLE " + schema() + ".ledger (amount INTEGER)");
        update(directWriter(), "INSERT INTO " + schema() + ".ledger VALUES (1)");

        final ProviderException refusal = catchThrowableOfType(ProviderException.class,
                () -> update(directWriter(), "UPDATE " + schema() + ".ledger SET amount = 2"));

        assertThat(refusal.sqlState()).isEqualTo("55000");
        assertThat(problems()).extracting(CaptureReadiness.CaptureProblem::kind)
                .containsExactly(CaptureProblemKind.TABLE_WITHOUT_KEY);
        assertThat(problems().getFirst().message()).startsWith("E-PG-17");
    }

    // [itest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void theDbaMayNeitherCaptureNorCreateThePublication() throws ProviderException {
        final CaptureReadiness asDba = new PostgresqlCaptureReadiness((endpoint, login) -> {
            try {
                return new PostgresqlLogApplier.Connected(SharedTestDatabase.asDba(), () -> {
                    // nothing else to release
                });
            } catch (final SQLException exception) {
                throw JdbcProviderSession.refused(exception);
            }
        });
        final NativeTransactionLogReader.Capture elsewhere = new NativeTransactionLogReader.Capture(schema(),
                schema() + "_other");

        assertThat(asDba.check(null, new LoginCredentials.Password(SharedTestDatabase.DBA, new char[0]), elsewhere))
                .extracting(CaptureReadiness.CaptureProblem::kind)
                .containsExactly(CaptureProblemKind.NO_RIGHT_TO_CAPTURE, CaptureProblemKind.PUBLICATION_MISSING);
    }

    private static Connection superuserConnection() {
        final PostgreSQLContainer container = SharedTestDatabase.container();
        try {
            return DriverManager.getConnection(container.getJdbcUrl(), container.getUsername(), container.getPassword());
        } catch (final SQLException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
