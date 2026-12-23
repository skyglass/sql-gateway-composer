package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.CaptureReadiness.CaptureProblem;
import net.skycomposer.sgc.database.spi.CaptureReadiness.CaptureProblemKind;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.Capture;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CaptureHealth;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CaptureSession;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader.CaptureState;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.ResultRows;
import net.skycomposer.sgc.database.spi.StatementResult;

/**
 * The statements of PostgreSQL's change capture and its decisions on the database's answers (ADR-212, ADR-213), on a
 * JDBC connection and a provider session that record them.
 */
class PostgresqlChangeCaptureTest {
    private static final Capture BANK = new Capture("bank", "sgc_capture_bank");
    private static final LoginCredentials LOGIN = new LoginCredentials.Password("sgc_capture", new char[0]);
    private final Map<String, List<Object[]>> answers = new LinkedHashMap<>();
    private final Map<String, SQLException> refusals = new LinkedHashMap<>();
    private final List<String> statements = new ArrayList<>();
    private final List<Object> parameters = new ArrayList<>();
    private final AtomicBoolean released = new AtomicBoolean();
    private boolean refuseAutocommit;
    private boolean refuseClose;

    // [utest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void startsByCreatingWhatIsMissingAndIgnoresWhatAnotherInstanceCreatedAtTheSameTime() throws ProviderException {
        this.refusals.put("pg_create_logical_replication_slot", new SQLException("exists", "42710"));
        try (CaptureSession session = reader().open(null, LOGIN, BANK)) {
            session.start();
        }

        assertThat(this.statements).containsExactly(
                "CREATE PUBLICATION \"sgc_capture_bank\" FOR TABLES IN SCHEMA \"bank\"",
                "SELECT pg_create_logical_replication_slot('sgc_capture_bank', 'pgoutput')");
        assertThat(this.released).isTrue();
    }

    // [utest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void startsNothingThatExistsAndPassesOtherRefusalsOn() throws ProviderException {
        this.answers.put("pg_publication", List.<Object[]>of(new Object[] { 1 }));
        this.answers.put("FROM pg_replication_slots WHERE slot_name = ?", List.<Object[]>of(new Object[] { 1 }));
        try (CaptureSession session = reader().open(null, LOGIN, BANK)) {
            session.start();
            assertThat(this.statements).isEmpty();
        }
        this.answers.clear();
        this.refusals.put("CREATE PUBLICATION", new SQLException("must be superuser", "42501"));
        try (CaptureSession session = reader().open(null, LOGIN, BANK)) {
            assertThat(catchThrowableOfType(ProviderException.class, session::start).sqlState()).isEqualTo("42501");
        }
    }

    // [utest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void readsPeeksAtTheSlotAndDecodesItsMessages() throws ProviderException {
        this.answers.put("pg_logical_slot_peek_binary_changes", List.of(new Object[] { begin() },
                new Object[] { origin() }, new Object[] { relation() }, new Object[] { insert() },
                new Object[] { commit() }));
        try (CaptureSession session = reader().open(null, LOGIN, BANK)) {
            assertThat(session.read(0)).singleElement().satisfies(transaction -> {
                assertThat(transaction.madeBy("sgc_gateway")).isTrue();
                assertThat(transaction.position()).isEqualTo("0/20");
            });
        }
        assertThat(this.parameters).containsExactly("sgc_capture_bank", 1, "sgc_capture_bank");
    }

    // [utest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void acknowledgesReportsHealthGivesTheStructureAndStops() throws ProviderException {
        this.answers.put("md5", List.<Object[]>of(new Object[] { "c0ffee" }));
        try (CaptureSession session = reader().open(null, LOGIN, BANK)) {
            session.acknowledge("0/20");
            assertThat(session.health()).isEqualTo(new CaptureHealth(CaptureState.MISSING, 0));
            this.answers.put("wal_status", List.<Object[]>of(new Object[] { "reserved", 4096L }));
            assertThat(session.health()).isEqualTo(new CaptureHealth(CaptureState.ACTIVE, 4096));
            this.answers.put("wal_status", List.<Object[]>of(new Object[] { "lost", 0L }));
            assertThat(session.health()).isEqualTo(new CaptureHealth(CaptureState.LOST, 0));
            assertThat(session.structure()).isEqualTo("c0ffee");
            session.stop();
        }
        assertThat(this.parameters).contains("0/20", "bank");
        assertThat(this.statements).containsExactly("DROP PUBLICATION IF EXISTS \"sgc_capture_bank\"");
    }

    // [utest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void passesEveryRefusalOfTheDatabaseOnUnchanged() throws ProviderException {
        this.refusals.put("SELECT", new SQLException("can no longer access replication slot", "55000"));
        this.refusals.put("DROP", new SQLException("in use", "55006"));
        this.refuseClose = true;
        try (CaptureSession session = reader().open(null, LOGIN, BANK)) {
            assertThat(catchThrowableOfType(ProviderException.class, () -> session.read(10)).sqlState())
                    .isEqualTo("55000");
            assertThat(catchThrowableOfType(ProviderException.class, () -> session.acknowledge("0/1")).sqlState())
                    .isEqualTo("55000");
            assertThat(catchThrowableOfType(ProviderException.class, session::health).sqlState()).isEqualTo("55000");
            assertThat(catchThrowableOfType(ProviderException.class, session::structure).sqlState())
                    .isEqualTo("55000");
            assertThat(catchThrowableOfType(ProviderException.class, session::stop).sqlState()).isEqualTo("55000");
        }
        assertThat(this.released).as("released though the connection was closed already").isTrue();
    }

    // [utest -> dsn~change-capture-through-provider-parts~1]
    @Test
    void anOpeningThatFailsReleasesItsConnection() {
        this.refuseAutocommit = true;
        assertThat(catchThrowableOfType(ProviderException.class, () -> reader().open(null, LOGIN, BANK)).sqlState())
                .isEqualTo("08006");
        assertThat(this.released).isTrue();
    }

    // [utest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void readinessAsksForTheSettingsAndTheTablesWithoutAKey() throws ProviderException {
        this.answers.put("relreplident", List.<Object[]>of(new Object[] { "ledger" }));
        this.answers.put("current_setting", List.<Object[]>of(new Object[] { "logical", "-1", true, false, true }));

        assertThat(new PostgresqlCaptureReadiness(this::connected).check(null, LOGIN, BANK))
                .extracting(CaptureProblem::kind).containsExactly(CaptureProblemKind.UNBOUNDED_LOG_RETENTION,
                        CaptureProblemKind.TABLE_WITHOUT_KEY);
        assertThat(this.parameters).containsExactly("bank", "sgc_capture_bank");
        assertThat(this.released).isTrue();

        this.refusals.put("current_setting", new SQLException("permission denied", "42501"));
        this.refuseClose = true;
        assertThat(catchThrowableOfType(ProviderException.class, () -> new PostgresqlCaptureReadiness(this::connected)
                .check(null, LOGIN, BANK)).sqlState()).isEqualTo("42501");
    }

    // [utest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void marksASessionWithAReplicationOriginItCreatesWhenMissing() throws ProviderException {
        final List<String> run = new ArrayList<>();
        final ProviderSession session = session(run, Map.of());

        new PostgresqlOwnCommitMarker().mark(session, "sgc_gateway");
        new PostgresqlOwnCommitMarker().unmark(session);

        assertThat(run).containsExactly("SELECT pg_replication_origin_create('sgc_gateway') WHERE NOT EXISTS (SELECT "
                + "FROM pg_replication_origin WHERE roname = 'sgc_gateway')",
                "SELECT pg_replication_origin_session_setup('sgc_gateway')", "SELECT pg_replication_origin_session_reset()");
    }

    // [utest -> dsn~detect-direct-writes-by-the-mark-of-the-gateways-own-commits~1]
    @Test
    void aMarkCreatedByAnotherSessionAtTheSameTimeIsUsedAndOtherRefusalsPassOn() throws ProviderException {
        final List<String> run = new ArrayList<>();
        new PostgresqlOwnCommitMarker().mark(session(run, Map.of("pg_replication_origin_create", "23505")),
                "sgc_gateway");
        assertThat(run).last().asString().contains("session_setup");

        final PostgresqlOwnCommitMarker marker = new PostgresqlOwnCommitMarker();
        final ProviderSession refusing = session(new ArrayList<>(), Map.of("pg_replication_origin_create", "42501"));
        assertThat(catchThrowableOfType(ProviderException.class, () -> marker.mark(refusing, "sgc_gateway"))
                .sqlState()).isEqualTo("42501");
        final ProviderSession plain = session(run, Map.of());
        assertThatThrownBy(() -> marker.mark(plain, "Gateway'; --"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("lower-case identifier");
    }

    private PostgresqlNativeTransactionLogReader reader() {
        return new PostgresqlNativeTransactionLogReader(this::connected);
    }

    private PostgresqlLogApplier.Connected connected(final Object endpoint, final LoginCredentials login) {
        return new PostgresqlLogApplier.Connected(connection(), () -> this.released.set(true));
    }

    private Connection connection() {
        final Statement statement = fake(Statement.class, (method, arguments) -> {
            if ("execute".equals(method)) {
                final String sql = (String) arguments[0];
                this.statements.add(sql);
                refuse(sql);
            }
            return null;
        });
        return fake(Connection.class, (method, arguments) -> switch (method) {
            case "createStatement" -> statement;
            case "prepareStatement" -> prepared((String) arguments[0]);
            case "setAutoCommit" -> {
                if (this.refuseAutocommit) {
                    throw new SQLException("connection lost", "08006");
                }
                yield null;
            }
            case "close" -> {
                if (this.refuseClose) {
                    throw new SQLException("closed", "08003");
                }
                yield null;
            }
            default -> null;
        });
    }

    private PreparedStatement prepared(final String sql) {
        return fake(PreparedStatement.class, (method, arguments) -> switch (method) {
            case "setString", "setInt" -> this.parameters.add(arguments[1]);
            case "executeQuery" -> {
                refuse(sql);
                yield rows(this.answers.entrySet().stream().filter(answer -> sql.contains(answer.getKey()))
                        .map(Map.Entry::getValue).findFirst().orElse(List.of()));
            }
            default -> null;
        });
    }

    private void refuse(final String sql) throws SQLException {
        for (final Map.Entry<String, SQLException> refusal : this.refusals.entrySet()) {
            if (sql.contains(refusal.getKey())) {
                throw refusal.getValue();
            }
        }
    }

    private static ResultSet rows(final List<Object[]> rows) {
        final int[] row = { -1 };
        return fake(ResultSet.class, (method, arguments) -> switch (method) {
            case "next" -> ++row[0] < rows.size();
            case "getString", "getBytes", "getLong", "getBoolean" -> rows.get(row[0])[(Integer) arguments[0] - 1];
            default -> null;
        });
    }

    private static ProviderSession session(final List<String> run, final Map<String, String> refusals) {
        final ResultRows rows = fake(ResultRows.class, (method, arguments) -> "fetch".equals(method) ? List.of()
                : null);
        return fake(ProviderSession.class, (method, arguments) -> {
            if (!"execute".equals(method)) {
                return null;
            }
            final String sql = (String) arguments[0];
            for (final Map.Entry<String, String> refusal : refusals.entrySet()) {
                if (sql.contains(refusal.getKey())) {
                    throw new ProviderException(refusal.getValue(), "refused", null);
                }
            }
            run.add(sql);
            return sql.contains("reset") ? new StatementResult.UpdateCount(0) : new StatementResult.Rows(rows);
        });
    }

    private static byte[] begin() {
        return bytes('B', new byte[8], new byte[] { 0, 0, 0, 0, 0, 0, 0, 1 }, new byte[4]);
    }

    private static byte[] origin() {
        return bytes('O', new byte[8], "sgc_gateway\0".getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] relation() {
        return bytes('R', new byte[] { 0, 0, 0, 7 }, "bank\0account\0".getBytes(StandardCharsets.UTF_8),
                new byte[] { 'd', 0, 1, 1 }, "id\0".getBytes(StandardCharsets.UTF_8), new byte[8]);
    }

    private static byte[] insert() {
        return bytes('I', new byte[] { 0, 0, 0, 7, 'N', 0, 1, 't', 0, 0, 0, 1, '1' });
    }

    private static byte[] commit() {
        return bytes('C', new byte[1], new byte[8], new byte[] { 0, 0, 0, 0, 0, 0, 0, 0x20 }, new byte[8]);
    }

    private static byte[] bytes(final char kind, final byte[]... parts) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(kind);
        for (final byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    @FunctionalInterface
    private interface Behavior {
        Object answer(String method, Object[] arguments) throws Exception;
    }

    private static <T> T fake(final Class<T> type, final Behavior behavior) {
        return type.cast(java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] { type },
                (proxy, method, arguments) -> {
                    final Object answer = behavior.answer(method.getName(), arguments == null ? new Object[0]
                            : arguments);
                    if (answer == null && method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (answer == null && method.getReturnType() == int.class) {
                        return 0;
                    }
                    return answer;
                }));
    }
}
