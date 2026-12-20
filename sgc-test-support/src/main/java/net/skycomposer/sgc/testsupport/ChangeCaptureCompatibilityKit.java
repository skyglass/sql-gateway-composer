package net.skycomposer.sgc.testsupport;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.CaptureReadiness;
import net.skycomposer.sgc.database.spi.CaptureReadiness.CaptureProblem;
import net.skycomposer.sgc.database.spi.CaptureReadiness.CaptureProblemKind;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.Capture;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CaptureSession;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CaptureState;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CapturedChange;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CapturedTransaction;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CapturedValue;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.ChangeKind;
import net.skycomposer.sgc.database.spi.OwnCommitMarker;
import net.skycomposer.sgc.database.spi.ProviderEndpoint;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.StatementResult;

/**
 * The contract of change capture every database provider with {@code CHANGE_CAPTURE} passes (ADR-212, ADR-213): a
 * provider's test extends the kit and names its parts, its database, and three sessions; the tests use only standard
 * SQL in a schema of their own, which they drop afterwards with the capture.
 */
public abstract class ChangeCaptureCompatibilityKit {
    private static final int ALL = 1_000;
    private static final String MARK = "sgc_kit_gateway";
    private static final String INSERT_INTO = "INSERT INTO ";
    private static final String UPDATE = "UPDATE ";
    private static final String FIRST_ROW = " (id, balance) VALUES (1, 100)";
    private static final String BALANCE = "balance";
    private final String schema = "capture_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
            .toLowerCase(Locale.ROOT);
    private final Capture capture = new Capture(this.schema, this.schema);
    private final java.util.Map<String, ProviderSession> sessions = new java.util.HashMap<>();
    private CaptureSession session;

    /** @return the provider's reader */
    protected abstract NativeTransactionLogReader reader();

    /** @return the provider's marker of the gateway's own commits */
    protected abstract OwnCommitMarker marker();

    /** @return the provider's readiness check */
    protected abstract CaptureReadiness readiness();

    /** @return the database */
    protected abstract ProviderEndpoint endpoint();

    /** @return the capture login, prepared as the provider's guide says */
    protected abstract LoginCredentials captureLogin();

    /** @return a new session of the login that creates, owns, and drops the test's schema */
    protected abstract ProviderSession newAdministrator();

    /** @return a new session of a login that writes the schema directly, past the gateway, such as its owner */
    protected abstract ProviderSession newDirectWriter();

    /** @return a new session of the gateway's own login, which the marker may mark and which may write the schema */
    protected abstract ProviderSession newGatewayWriter();

    /** Creates the test's schema with a table, and opens and starts the capture. */
    @BeforeEach
    void schemaAndCaptureOfItsOwn() throws ProviderException {
        update(administrator(), "CREATE SCHEMA " + this.schema);
        update(administrator(), "CREATE TABLE " + table() + " (id INTEGER PRIMARY KEY, balance INTEGER)");
        this.session = reader().open(endpoint(), captureLogin(), this.capture);
        this.session.start();
    }

    /** Stops the capture and drops the schema. */
    @AfterEach
    void dropCaptureAndSchema() throws ProviderException {
        try {
            this.session.stop();
            this.session.close();
        } finally {
            try {
                update(administrator(), "DROP SCHEMA " + this.schema + " CASCADE");
            } finally {
                this.sessions.values().forEach(ProviderSession::close);
                this.sessions.clear();
            }
        }
    }

    /** @return the test's session that creates and drops its schema */
    protected final ProviderSession administrator() {
        return this.sessions.computeIfAbsent("administrator", _ -> newAdministrator());
    }

    /** @return the test's session that writes the schema directly */
    protected final ProviderSession directWriter() {
        return this.sessions.computeIfAbsent("direct", _ -> newDirectWriter());
    }

    /** @return the test's session of the gateway's own login */
    protected final ProviderSession gatewayWriter() {
        return this.sessions.computeIfAbsent("gateway", _ -> newGatewayWriter());
    }

    // [itest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void readsEveryRowChangeInCommitOrderWithItsCommitTime() throws ProviderException {
        final Instant before = Instant.now().minusSeconds(5);
        update(directWriter(), INSERT_INTO + table() + FIRST_ROW);
        update(directWriter(), UPDATE + table() + " SET balance = 150 WHERE id = 1");
        update(directWriter(), "DELETE FROM " + table() + " WHERE id = 1");
        update(directWriter(), INSERT_INTO + table() + " (id, balance) VALUES (2, NULL)");
        update(directWriter(), "TRUNCATE TABLE " + table());

        final List<CapturedTransaction> read = this.session.read(ALL);

        assertThat(read).extracting(transaction -> transaction.changes().getFirst().kind()).containsExactly(
                ChangeKind.INSERT, ChangeKind.UPDATE, ChangeKind.DELETE, ChangeKind.INSERT, ChangeKind.TRUNCATE);
        assertThat(read.getFirst().changes().getFirst()).isEqualTo(new CapturedChange(ChangeKind.INSERT, this.schema,
                "account", List.of(new CapturedValue("id", "1"), new CapturedValue(BALANCE, "100"))));
        assertThat(read.get(1).changes().getFirst().values()).contains(new CapturedValue(BALANCE, "150"));
        assertThat(read.get(2).changes().getFirst().values()).containsExactly(new CapturedValue("id", "1"));
        assertThat(read.get(3).changes().getFirst().values()).contains(new CapturedValue(BALANCE, null));
        assertThat(read).extracting(CapturedTransaction::commitTime).isSorted()
                .allSatisfy(time -> assertThat(time).isBetween(before, Instant.now().plus(Duration.ofSeconds(5))));
        assertThat(read).extracting(CapturedTransaction::position).doesNotHaveDuplicates();
    }

    // [itest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void tellsTheGatewaysOwnCommitsFromDirectWrites() throws ProviderException {
        final ProviderSession gateway = gatewayWriter();
        marker().mark(gateway, MARK);
        try {
            update(gateway, INSERT_INTO + table() + FIRST_ROW);
        } finally {
            marker().unmark(gateway);
        }
        update(directWriter(), UPDATE + table() + " SET balance = 90 WHERE id = 1");
        update(gateway, UPDATE + table() + " SET balance = 80 WHERE id = 1");

        final List<CapturedTransaction> read = this.session.read(ALL);

        assertThat(read).extracting(transaction -> transaction.madeBy(MARK)).containsExactly(true, false, false);
    }

    // [itest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void deliversATransactionAgainAfterARestartUntilItIsAcknowledged() throws ProviderException {
        update(directWriter(), INSERT_INTO + table() + FIRST_ROW);
        final CapturedTransaction first = this.session.read(ALL).getFirst();
        this.session.close();
        this.session = reader().open(endpoint(), captureLogin(), this.capture);
        this.session.start();

        assertThat(this.session.read(ALL)).containsExactly(first);

        this.session.acknowledge(first.position());
        update(directWriter(), INSERT_INTO + table() + " (id, balance) VALUES (2, 200)");
        assertThat(this.session.read(ALL)).singleElement().satisfies(next -> assertThat(next.changes().getFirst()
                .values()).contains(new CapturedValue("id", "2")));
    }

    // [itest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void seesATableChangeInTheStructureThoughTheLogDoesNotReportIt() throws ProviderException {
        final String before = this.session.structure();
        assertThat(this.session.structure()).isEqualTo(before);

        update(administrator(), "ALTER TABLE " + table() + " ADD COLUMN note VARCHAR(40)");

        assertThat(this.session.structure()).isNotEqualTo(before);
        assertThat(this.session.read(ALL)).isEmpty();
    }

    // [itest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void reportsItsHealthFromStartToStop() throws ProviderException {
        assertThat(this.session.health().state()).isEqualTo(CaptureState.ACTIVE);
        this.session.start();
        assertThat(this.session.health().state()).as("a second start changes nothing").isEqualTo(CaptureState.ACTIVE);

        this.session.stop();

        assertThat(this.session.health().state()).isEqualTo(CaptureState.MISSING);
        this.session.start();
    }

    // [itest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void readinessReportsOnlyATableWithoutAKey() throws ProviderException {
        assertThat(readiness().check(endpoint(), captureLogin(), this.capture)).isEmpty();

        update(administrator(), "CREATE TABLE " + this.schema + ".ledger (amount INTEGER)");

        assertThat(readiness().check(endpoint(), captureLogin(), this.capture)).singleElement().satisfies(problem -> {
            assertThat(problem.kind()).isEqualTo(CaptureProblemKind.TABLE_WITHOUT_KEY);
            assertThat(problem.subject()).isEqualTo(this.schema + ".ledger");
            assertThat(problem.message()).contains(this.schema + ".ledger");
        });
    }

    /** @return the test's schema */
    protected final String schema() {
        return this.schema;
    }

    /** @return the capture's session */
    protected final CaptureSession session() {
        return this.session;
    }

    /** @return the test's problems, for a provider's own tests */
    protected final List<CaptureProblem> problems() throws ProviderException {
        return readiness().check(endpoint(), captureLogin(), this.capture);
    }

    private String table() {
        return this.schema + ".account";
    }

    /**
     * Runs a statement in its own transaction.
     *
     * @param session the session
     * @param sql     the statement
     * @throws ProviderException when the database refuses it
     */
    protected static void update(final ProviderSession session, final String sql) throws ProviderException {
        if (session.execute(sql) instanceof StatementResult.Rows(final var rows)) {
            rows.fetch(1);
            rows.close();
        }
    }
}
