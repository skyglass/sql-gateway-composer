package net.skycomposer.sgc.database.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The JDBC provider session on an in-memory database: statements, results, metadata, and errors as the driver gives them. */
class JdbcProviderSessionTest {
    private final AtomicBoolean released = new AtomicBoolean();
    private JdbcProviderSession session;

    @BeforeEach
    void open() throws Exception {
        this.session = new JdbcProviderSession(DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID()),
                () -> this.released.set(true));
        this.session.execute("CREATE TABLE account (id INTEGER PRIMARY KEY, owner VARCHAR(20) NOT NULL)");
    }

    @AfterEach
    void close() {
        this.session.close();
    }

    // [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
    @Test
    void readsTheSessionsSettingsWithTheProvidersReaderAndRefusesWhatTheDriverCannotTell() throws Exception {
        final SessionSettings utc = SessionSettings.of(java.util.Map.of("TimeZone", "UTC"));
        try (JdbcProviderSession read = new JdbcProviderSession(DriverManager.getConnection("jdbc:h2:mem:"
                + UUID.randomUUID()), () -> { }, java.util.Set.of(), connection -> utc);
                JdbcProviderSession failing = new JdbcProviderSession(DriverManager.getConnection("jdbc:h2:mem:"
                        + UUID.randomUUID()), () -> { }, java.util.Set.of(), connection -> {
                            throw new SQLException("no settings", "08006");
                        })) {
            assertThat(read.settings()).isEqualTo(utc);
            assertThat(catchThrowableOfType(ProviderException.class, failing::settings).sqlState()).isEqualTo("08006");
        }
        assertThat(this.session.settings()).isEqualTo(SessionSettings.none());
    }

    @Test
    void returnsAnUpdateCountOrRowsInChunks() throws ProviderException {
        assertThat(this.session.execute("INSERT INTO account VALUES (1, 'ben'), (2, 'ada'), (3, 'eve')"))
                .isEqualTo(new StatementResult.UpdateCount(3));
        try (ResultRows rows = rows("SELECT id, owner FROM account ORDER BY id")) {
            assertThat(rows.columns()).containsExactly(
                    new ResultColumn("ID", "INTEGER", "INTEGER", 32, 0, false),
                    new ResultColumn("OWNER", "VARCHAR", "CHARACTER VARYING", 20, 0, false));
            assertThat(rows.fetch(2)).containsExactly(List.of(1, "ben"), List.of(2, "ada"));
            assertThat(rows.fetch(2)).containsExactly(List.of(3, "eve"));
            assertThat(rows.fetch(2)).isEmpty();
            assertThat(rows.fetch(2)).isEmpty();
        }
    }

    @Test
    void readsTheTypesItsProviderNamesAsZonedWithTheirOffset() throws Exception {
        try (JdbcProviderSession zoned = new JdbcProviderSession(DriverManager.getConnection("jdbc:h2:mem:"
                + UUID.randomUUID()), () -> {
                    // nothing to release
                }, java.util.Set.of("TIMESTAMP", "TIME"));
                ResultRows rows = ((StatementResult.Rows) zoned.execute("SELECT TIMESTAMP '2026-12-08 09:59:30', "
                        + "TIME '09:59:30', DATE '2026-12-08'")).rows()) {
            assertThat(rows.fetch(1).getFirst()).satisfiesExactly(
                    at -> assertThat(at).isInstanceOf(java.time.OffsetDateTime.class),
                    clock -> assertThat(clock).isInstanceOf(java.time.OffsetTime.class),
                    day -> assertThat(day).isEqualTo(java.time.LocalDate.of(2026, 12, 8)));
        }
        try (ResultRows rows = rows("SELECT TIMESTAMP '2026-12-08 09:59:30', TIME '09:59:30'")) {
            assertThat(rows.fetch(1).getFirst()).containsExactly(java.time.LocalDateTime.of(2026, 12, 8, 9, 59, 30),
                    java.time.LocalTime.of(9, 59, 30));
        }
    }

    // [utest -> dsn~autocommit-results-stream-with-a-cursor~1]
    @Test
    void streamsAnAutocommitResultInAnImplicitTransactionAndKeepsItsRestForTheNextStatement() throws Exception {
        this.session.execute("INSERT INTO account VALUES (1, 'ben'), (2, 'ada'), (3, 'eve')");
        final ResultRows rows = rows("SELECT owner FROM account ORDER BY id");
        assertThat(rows.fetch(1)).containsExactly(List.of("ben"));
        assertThat(this.session.execute("INSERT INTO account VALUES (4, 'joe')")).isEqualTo(
                new StatementResult.UpdateCount(1));
        assertThat(rows.fetch(5)).containsExactly(List.of("ada"), List.of("eve"));
        rows.close();
        try (ProviderSession.PreparedStatement select = this.session.prepare("SELECT owner FROM account WHERE id > ?")) {
            final ResultRows prepared = ((StatementResult.Rows) select.execute(List.of(3))).rows();
            this.session.setAutocommit(false);
            assertThat(prepared.fetch(5)).containsExactly(List.of("joe"));
            this.session.rollback();
            this.session.setAutocommit(true);
        }
        try (ResultRows count = rows("SELECT COUNT(*) FROM account")) {
            assertThat(count.fetch(1)).containsExactly(List.of(4L));
        }
    }

    @Test
    void rollsTheImplicitTransactionOfAFailedStatementBackAndStaysInAutocommit() throws ProviderException {
        assertThatThrownBy(() -> this.session.execute("INSERT INTO account VALUES (1, NULL)"))
                .isInstanceOf(ProviderException.class);
        this.session.execute("INSERT INTO account VALUES (1, 'ben')");
        this.session.rollback();
        try (ResultRows count = rows("SELECT COUNT(*) FROM account")) {
            assertThat(count.fetch(1)).as("autocommit kept the insert").containsExactly(List.of(1L));
        }
    }

    @Test
    void preparesAndRunsWithParametersAndInBatches() throws ProviderException {
        try (ProviderSession.PreparedStatement insert = this.session.prepare("INSERT INTO account VALUES (?, ?)")) {
            assertThat(insert.execute(List.of(1, "ben"))).isEqualTo(new StatementResult.UpdateCount(1));
            assertThat(insert.executeBatch(List.of(List.of(2, "ada"), List.of(3, "eve")))).containsExactly(1, 1);
        }
        try (ProviderSession.PreparedStatement select = this.session.prepare("SELECT owner FROM account WHERE id = ?")) {
            final ResultRows rows = ((StatementResult.Rows) select.execute(List.of(3))).rows();
            assertThat(rows.fetch(5)).containsExactly(List.of("eve"));
            rows.close();
        }
    }

    @Test
    void runsABatchAndKeepsTheDatabasesErrors() {
        final ProviderException refusal = catchThrowableOfType(ProviderException.class,
                () -> this.session.executeBatch(List.of("INSERT INTO account VALUES (1, 'ben')",
                        "INSERT INTO account VALUES (1, 'ada')")));
        assertThat(refusal.sqlState()).isEqualTo("23505");
        assertThat(refusal.getCause()).isInstanceOf(SQLException.class);
        assertThat(catchThrowableOfType(ProviderException.class, () -> this.session.execute("SELECT * FROM nothing"))
                .sqlState()).isEqualTo("42S02");
        assertThat(catchThrowableOfType(ProviderException.class, () -> this.session.prepare("SELECT FROM WHERE"))
                .sqlState()).startsWith("42");
    }

    @Test
    void setsTheCurrentSchemaAndAnswersTimesAsJavaTime() throws ProviderException {
        this.session.execute("CREATE SCHEMA accounts");
        this.session.setCurrentSchema("ACCOUNTS");
        assertThat(this.session.currentSchema()).isEqualTo("ACCOUNTS");
        try (ResultRows rows = rows("SELECT DATE '2026-12-10', TIME '12:00:00', TIMESTAMP '2026-12-10 12:00:00', "
                + "TIMESTAMP WITH TIME ZONE '2026-12-10 12:00:00+01:00'")) {
            assertThat(rows.fetch(1)).containsExactly(List.of(java.time.LocalDate.of(2026, 12, 10),
                    java.time.LocalTime.of(12, 0), java.time.LocalDateTime.of(2026, 12, 10, 12, 0),
                    java.time.OffsetDateTime.parse("2026-12-10T12:00+01:00")));
        }
        assertThatThrownBy(() -> this.session.setCurrentSchema("MISSING")).isInstanceOf(ProviderException.class);
    }

    @Test
    void commitsRollsBackAndAnswersMetadata() throws ProviderException {
        this.session.setAutocommit(false);
        assertThat(this.session.executeBatch(List.of("INSERT INTO account VALUES (1, 'ben')"))).containsExactly(1);
        this.session.commit();
        this.session.execute("INSERT INTO account VALUES (2, 'ada')");
        this.session.rollback();
        this.session.setAutocommit(true);
        try (ResultRows rows = rows("SELECT COUNT(*) FROM account")) {
            assertThat(rows.fetch(1)).containsExactly(List.of(1L));
        }
        assertThat(fetchAll(new MetadataQuery.Schemas(null, "PUBLIC"))).hasSize(1);
        assertThat(fetchAll(new MetadataQuery.Tables(null, "PUBLIC", "ACCOUNT", List.of("TABLE")))).hasSize(1);
        assertThat(fetchAll(new MetadataQuery.Tables(null, "PUBLIC", "ACCOUNT", List.of()))).hasSize(1);
        assertThat(fetchAll(new MetadataQuery.Columns(null, "PUBLIC", "ACCOUNT", null))).hasSize(2);
        assertThat(fetchAll(new MetadataQuery.PrimaryKeys(null, "PUBLIC", "ACCOUNT"))).hasSize(1);
        assertThat(fetchAll(new MetadataQuery.Types())).isNotEmpty();
    }

    @Test
    void cancelsNothingWhenIdleAndReleasesOnceClosed() {
        this.session.cancel();
        this.session.close();
        assertThat(this.released).isTrue();
        assertThat(catchThrowableOfType(ProviderException.class, () -> this.session.commit()).sqlState())
                .isNotEmpty();
        assertThat(catchThrowableOfType(ProviderException.class, () -> this.session.rollback())).isNotNull();
        assertThat(catchThrowableOfType(ProviderException.class, () -> this.session.setAutocommit(false)))
                .isNotNull();
        assertThat(catchThrowableOfType(ProviderException.class,
                () -> this.session.metadata(new MetadataQuery.Types()))).isNotNull();
        assertThat(catchThrowableOfType(ProviderException.class, () -> this.session.execute("SELECT 1")))
                .isNotNull();
        this.session.close();
    }

    @Test
    void mapsAnUnknownTypeCodeToOther() throws ProviderException {
        try (ResultRows rows = rows("SELECT CAST(NULL AS GEOMETRY) AS shape")) {
            assertThat(rows.columns().getFirst().type()).isIn("OTHER", "BINARY", "VARBINARY");
        }
    }

    private List<List<Object>> fetchAll(final MetadataQuery query) throws ProviderException {
        try (ResultRows rows = this.session.metadata(query)) {
            return rows.fetch(1_000);
        }
    }

    private ResultRows rows(final String query) throws ProviderException {
        return ((StatementResult.Rows) this.session.execute(query)).rows();
    }

    // [utest -> dsn~autocommit-results-stream-with-a-cursor~1]
    @Test
    void keepsTheImplicitTransactionWritableAndMakesTheClientsOwnTransactionsReadOnly() throws Exception {
        final Recorded recorded = new Recorded(DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID()));
        try (JdbcProviderSession readOnly = new JdbcProviderSession(recorded.connection(), () -> { })) {
            readOnly.execute("CREATE TABLE t (id INTEGER)");
            readOnly.setReadOnly(true);
            assertThat(recorded.connection().isReadOnly()).isFalse();
            try (var _ = ((StatementResult.Rows) readOnly.execute("SELECT 1")).rows()) {
                assertThat(readOnly.execute("INSERT INTO t VALUES (1)")).isEqualTo(new StatementResult.UpdateCount(1));
            }
            readOnly.setAutocommit(false);
            assertThat(recorded.connection().isReadOnly()).isTrue();
            readOnly.setReadOnly(false);
            assertThat(recorded.connection().isReadOnly()).isFalse();
            readOnly.setReadOnly(true);
            assertThat(recorded.connection().isReadOnly()).isTrue();
            readOnly.execute("SELECT 1");
            readOnly.setAutocommit(true);
            assertThat(recorded.connection().isReadOnly()).isFalse();
        }
    }

    // [utest -> dsn~autocommit-results-stream-with-a-cursor~1]
    @Test
    void releasesTheTransactionOfAResultItsClientStoppedReadingAndKeepsItsRestUpToTheLimit() throws Exception {
        final Recorded recorded = new Recorded(DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID()));
        try (JdbcProviderSession idle = new JdbcProviderSession(recorded.connection(), () -> { })) {
            assertThat(idle.releaseIdleResult(0)).isEqualTo(ProviderSession.IdleRelease.NOTHING_HELD);
            idle.execute("CREATE TABLE t (id INTEGER, note VARCHAR(20))");
            idle.execute("INSERT INTO t VALUES (1, 'aaaa'), (2, 'bbbb'), (3, 'cccc')");
            final ResultRows kept = ((StatementResult.Rows) idle.execute("SELECT id, note FROM t ORDER BY id")).rows();
            assertThat(kept.fetch(1)).containsExactly(List.of(1, "aaaa"));
            assertThat(recorded.connection().getAutoCommit()).isFalse();
            assertThat(idle.releaseIdleResult(1_000)).isEqualTo(ProviderSession.IdleRelease.RELEASED);
            assertThat(recorded.connection().getAutoCommit()).isTrue();
            assertThat(kept.fetch(5)).containsExactly(List.of(2, "bbbb"), List.of(3, "cccc"));
            kept.close();
            idle.releaseIdleResult(0);

            final ResultRows refused = ((StatementResult.Rows) idle.execute("SELECT id, note FROM t ORDER BY id")).rows();
            assertThat(refused.fetch(1)).hasSize(1);
            assertThat(idle.releaseIdleResult(50)).isEqualTo(ProviderSession.IdleRelease.CLOSED);
            assertThat(recorded.connection().getAutoCommit()).isTrue();
            final ProviderException tooLarge = catchThrowableOfType(ProviderException.class, () -> refused.fetch(5));
            assertThat(tooLarge.sqlState()).isEqualTo("54000");
            assertThat(tooLarge).hasMessageContaining("E-SPI-6").hasMessageContaining("50 bytes");
            refused.close();
            assertThat(idle.execute("SELECT COUNT(*) FROM t")).isInstanceOf(StatementResult.Rows.class);
        }
    }

    @Test
    void namesTheApplicationInTheDatabaseSession() throws Exception {
        final Recorded recorded = new Recorded(DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID()));
        try (JdbcProviderSession named = new JdbcProviderSession(recorded.connection(), () -> { })) {
            named.setApplicationName("bank-app");
            assertThat(recorded.clientInfo).containsEntry("ApplicationName", "bank-app");
        }
        final JdbcProviderSession closed = new JdbcProviderSession(recorded.connection(), () -> { });
        closed.close();
        closed.setApplicationName("x");
        assertThat(catchThrowableOfType(ProviderException.class, () -> closed.setReadOnly(true))).isNotNull();
    }

    /** A connection that keeps its client info and read-only flag itself, as PostgreSQL's driver does. */
    private static final class Recorded implements java.lang.reflect.InvocationHandler {
        private final java.sql.Connection target;
        private final java.util.Map<String, String> clientInfo = new java.util.HashMap<>();
        private boolean readOnly;
        private final java.sql.Connection proxy;

        Recorded(final java.sql.Connection target) {
            this.target = target;
            this.proxy = (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { java.sql.Connection.class }, this);
        }

        java.sql.Connection connection() {
            return this.proxy;
        }

        @Override
        public Object invoke(final Object self, final java.lang.reflect.Method method, final Object[] arguments)
                throws Throwable {
            if (this.target.isClosed() && !"isClosed".equals(method.getName())
                    && !"close".equals(method.getName())) {
                throw new java.sql.SQLClientInfoException("closed", "08003", 0, java.util.Map.of());
            }
            switch (method.getName()) {
            case "setClientInfo" -> {
                this.clientInfo.put((String) arguments[0], (String) arguments[1]);
                return null;
            }
            case "setReadOnly" -> {
                this.readOnly = (Boolean) arguments[0];
                return null;
            }
            case "isReadOnly" -> {
                return this.readOnly;
            }
            default -> {
                try {
                    return method.invoke(this.target, arguments);
                } catch (final java.lang.reflect.InvocationTargetException exception) {
                    throw exception.getCause();
                }
            }
            }
        }
    }
}
