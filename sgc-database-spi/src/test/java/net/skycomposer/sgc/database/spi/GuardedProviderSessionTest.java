package net.skycomposer.sgc.database.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** A provider's unchecked exception ends only its own session, with an error code (ADR-151). */
class GuardedProviderSessionTest {
    @Test
    void passesEverythingOnWhileTheProviderWorks() throws Exception {
        final GuardedProviderSession session = new GuardedProviderSession("h2", new JdbcProviderSession(
                DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID())));
        session.execute("CREATE TABLE t (id INTEGER)");
        assertThat(session.executeBatch(List.of("INSERT INTO t VALUES (1)"))).containsExactly(1);
        try (ProviderSession.PreparedStatement insert = session.prepare("INSERT INTO t VALUES (?)")) {
            assertThat(insert.execute(List.of(2))).isEqualTo(new StatementResult.UpdateCount(1));
            assertThat(insert.executeBatch(List.of(List.of(3)))).containsExactly(1);
        }
        session.setReadOnly(false);
        session.setApplicationName("bank-app");
        session.setCurrentSchema("PUBLIC");
        assertThat(session.currentSchema()).isEqualTo("PUBLIC");
        assertThat(session.settings()).isEqualTo(SessionSettings.none());
        session.setAutocommit(false);
        session.commit();
        session.rollback();
        session.metadata(new MetadataQuery.Types()).close();
        session.cancel();
        assertThat(session.ended()).isFalse();
        session.close();
        assertThat(session.ended()).isTrue();
        session.cancel();
    }

    @Test
    void endsTheSessionOnAnUncheckedExceptionOfTheProvider() {
        final Failing failing = new Failing();
        final GuardedProviderSession session = new GuardedProviderSession("broken", failing);
        final ProviderException refusal = catchThrowableOfType(ProviderException.class, () -> session.execute("x"));
        assertThat(refusal.sqlState()).isEqualTo(GuardedProviderSession.SESSION_ENDED);
        assertThat(refusal.getMessage()).startsWith("E-SPI-2: The database provider 'broken' failed")
                .contains("a bug").contains("Open a new session");
        assertThat(session.ended()).isTrue();
        assertThat(failing.closed).isTrue();
        assertThat(catchThrowableOfType(ProviderException.class, session::commit).getMessage())
                .contains("the session has ended");
    }

    @Test
    void endsTheSessionWhenAPreparedStatementFails() throws ProviderException {
        final GuardedProviderSession session = new GuardedProviderSession("broken", new Failing(true));
        final ProviderSession.PreparedStatement prepared = session.prepare("x");
        assertThat(catchThrowableOfType(ProviderException.class, () -> prepared.execute(List.of()))).isNotNull();
        assertThat(session.ended()).isTrue();
        for (final ThrowingCall call : List.<ThrowingCall>of(() -> prepared.executeBatch(List.of()), prepared::close,
                () -> session.executeBatch(List.of()), () -> session.metadata(new MetadataQuery.Types()),
                () -> session.setAutocommit(true), session::rollback, () -> session.releaseIdleResult(1))) {
            assertThat(catchThrowableOfType(ProviderException.class, call::call).sqlState()).isEqualTo("08006");
        }
    }

    @Test
    void hasNoReadOnlySessionsOrApplicationNameUnlessTheProviderOffersThem() throws ProviderException {
        final ProviderSession plain = new Failing();
        plain.setReadOnly(false);
        plain.setApplicationName("bank-app");
        assertThat(plain.releaseIdleResult(1)).isEqualTo(ProviderSession.IdleRelease.NOTHING_HELD);
        final ProviderException refusal = catchThrowableOfType(ProviderException.class, () -> plain.setReadOnly(true));
        assertThat(refusal.sqlState()).isEqualTo("0A000");
        assertThat(refusal.getMessage()).startsWith("E-SPI-5");
    }

    @FunctionalInterface
    private interface ThrowingCall {
        void call() throws ProviderException;
    }

    /** A provider session with a bug: every call throws, closing and cancelling too. */
    private static final class Failing implements ProviderSession {
        private final boolean preparesOnce;
        private boolean closed;

        Failing() {
            this(false);
        }

        Failing(final boolean preparesOnce) {
            this.preparesOnce = preparesOnce;
        }

        @Override
        public StatementResult execute(final String sql) {
            throw new IllegalStateException("a bug");
        }

        @Override
        public long[] executeBatch(final List<String> statements) {
            throw new IllegalStateException("a bug");
        }

        @Override
        public PreparedStatement prepare(final String sql) {
            if (!this.preparesOnce) {
                throw new IllegalStateException("a bug");
            }
            return new PreparedStatement() {
                @Override
                public StatementResult execute(final List<Object> parameters) {
                    throw new IllegalStateException("a bug");
                }

                @Override
                public long[] executeBatch(final List<List<Object>> parameterSets) {
                    throw new IllegalStateException("a bug");
                }

                @Override
                public void close() {
                    throw new IllegalStateException("a bug");
                }
            };
        }

        @Override
        public ResultRows metadata(final MetadataQuery query) {
            throw new IllegalStateException("a bug");
        }

        @Override
        public void setAutocommit(final boolean autocommit) {
            throw new IllegalStateException("a bug");
        }

        @Override
        public void commit() {
            throw new IllegalStateException("a bug");
        }

        @Override
        public void rollback() {
            throw new IllegalStateException("a bug");
        }

        @Override
        public void cancel() {
            throw new IllegalStateException("a bug");
        }

        @Override
        public void close() {
            this.closed = true;
            throw new IllegalStateException("a bug");
        }
    }
}
