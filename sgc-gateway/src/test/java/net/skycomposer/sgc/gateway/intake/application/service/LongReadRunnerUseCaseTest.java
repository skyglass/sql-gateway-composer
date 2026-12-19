package net.skycomposer.sgc.gateway.intake.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.ClientSessionFacts;
import net.skycomposer.sgc.database.spi.DatabasePassword;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.ResultColumn;
import net.skycomposer.sgc.database.spi.ResultRows;
import net.skycomposer.sgc.database.spi.ResultTables;
import net.skycomposer.sgc.database.spi.StatementResult;
import net.skycomposer.sgc.gateway.intake.application.port.LongReadDatabases;
import net.skycomposer.sgc.gateway.intake.application.port.LongReadMetrics;
import net.skycomposer.sgc.gateway.intake.application.port.LongReads;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.GatewayStatement;
import net.skycomposer.sgc.gateway.intake.domain.LongRead;
import net.skycomposer.sgc.gateway.intake.domain.LongReadAdmission;
import net.skycomposer.sgc.gateway.intake.domain.LongReadLease;
import net.skycomposer.sgc.gateway.intake.domain.LongReadState;
import net.skycomposer.sgc.gateway.intake.domain.StoredLongRead;

/** The long-read runner with an in-memory table of reads and a stand-in database. */
class LongReadRunnerUseCaseTest {
    private static final Instant NOW = Instant.parse("2026-12-19T09:00:00Z");
    private static final ClientSession SESSION = new ClientSession("rewind-bank", "transfers");
    private static final String READ = "SELECT * FROM transfers.transfer";

    private final InMemoryReads reads = new InMemoryReads();
    private final LongReadDatabases databases = mock(LongReadDatabases.class);
    private final ResultTables tables = mock(ResultTables.class);
    private final ProviderSession session = mock(ProviderSession.class);
    private final LongReadMetrics metrics = mock(LongReadMetrics.class);
    private final LongReadRunnerUseCase runner = new LongReadRunnerUseCase(this.reads, this.databases, this.metrics,
            new LongReadRunnerUseCase.Settings("gw-1", 2, 1_000, Duration.ofMinutes(30), Duration.ofHours(1),
                    Duration.ofSeconds(10), "sgc_results"), Runnable::run, Clock.fixed(NOW, ZoneOffset.UTC));

    private static ClientSessionAccess analyst(final Optional<LoginCredentials> kept, final boolean roleChanged) {
        return new ClientSessionAccess() {
            @Override
            public ClientSessionFacts facts(final java.util.Set<String> schemas) {
                return new ClientSessionFacts("analyst", false, java.util.Set.of());
            }

            @Override
            public boolean roleChanged() {
                return roleChanged;
            }

            @Override
            public Optional<LoginCredentials> keptLogin() {
                return kept;
            }

            @Override
            public List<List<String>> rows(final String sql) {
                return List.of(List.of("1", "10"), List.of("2", "20"));
            }
        };
    }

    private static Optional<LoginCredentials> password(final String user) {
        return Optional.of(new LoginCredentials.Password(user, DatabasePassword.of("secret".toCharArray())));
    }

    private void aDatabaseThatRuns(final long rows, final long size) throws ProviderException {
        when(this.databases.tables("rewind-bank")).thenReturn(Optional.of(this.tables));
        when(this.databases.open(eq("rewind-bank"), any())).thenReturn(this.session);
        when(this.tables.timeout(any())).thenReturn("timeout");
        when(this.tables.create(eq("sgc_results"), anyString(), eq(READ))).thenReturn("create");
        when(this.tables.columns(eq("sgc_results"), anyString())).thenReturn("columns");
        when(this.tables.size(eq("sgc_results"), anyString())).thenReturn("size");
        when(this.tables.select(eq("sgc_results"), anyString(), any(), eq(0L), any())).thenReturn("select");
        when(this.tables.drop(eq("sgc_results"), anyString())).thenReturn("drop");
        when(this.session.execute("timeout")).thenReturn(new StatementResult.UpdateCount(0));
        when(this.session.execute("create")).thenReturn(new StatementResult.UpdateCount(rows));
        when(this.session.execute("columns")).thenReturn(rowsOf("id", "amount"));
        when(this.session.execute("size")).thenReturn(rowsOf(Long.toString(size)));
        when(this.session.execute("drop")).thenReturn(new StatementResult.UpdateCount(0));
    }

    private static StatementResult rowsOf(final String... values) {
        final List<List<Object>> pending = new ArrayList<>();
        for (final String value : values) {
            pending.add(List.of(value));
        }
        return new StatementResult.Rows(new ResultRows() {
            private boolean fetched;

            @Override
            public List<ResultColumn> columns() {
                return List.of();
            }

            @Override
            public List<List<Object>> fetch(final int maximum) {
                final List<List<Object>> answer = this.fetched ? List.of() : pending;
                this.fetched = true;
                return answer;
            }

            @Override
            public void close() {
                // nothing to release
            }
        });
    }

    private String submit(final ClientSessionAccess access, final String key) {
        final GatewayAnswer answer = this.runner.submit(new GatewayStatement.SubmitQuery(READ, key), SESSION, access);
        assertThat(answer).isInstanceOf(GatewayAnswer.Rows.class);
        return ((GatewayAnswer.Rows) answer).rows().getFirst().getFirst();
    }

    // [utest -> dsn~asynchronous-queries-with-expiring-results~1]
    @Test
    void runsAnAdmittedReadIntoItsResultTableAndAnswersItsStatusAndPages() throws ProviderException {
        aDatabaseThatRuns(2, 100);
        final String queryId = submit(analyst(password("analyst"), false), "k-1");
        assertThat(this.reads.byId.get(queryId).read().state()).isEqualTo(LongReadState.COMPLETED);
        assertThat(this.reads.byId.get(queryId).columns()).containsExactly("id", "amount");
        assertThat(this.reads.byId.get(queryId).read().submission().sql()).isNotEqualTo(READ).hasSize(64);
        verify(this.session).close();
        verify(this.metrics).resultSize(100.0);
        verify(this.metrics).ended(LongReadState.COMPLETED, Duration.ZERO);

        final GatewayAnswer.Rows status = (GatewayAnswer.Rows) this.runner.status(
                new GatewayStatement.ShowQueryStatus(queryId), analyst(password("analyst"), false));
        assertThat(status.columns()).isEqualTo(LongReadRunnerUseCase.STATUS_COLUMNS);
        assertThat(status.rows().getFirst()).containsSubsequence(queryId, "completed");
        assertThat(status.rows().getFirst().get(5)).isEqualTo("2");

        final GatewayAnswer.Rows page = (GatewayAnswer.Rows) this.runner.result(
                new GatewayStatement.FetchQueryResult(queryId, 0, OptionalLong.empty()),
                analyst(password("analyst"), false));
        assertThat(page.columns()).containsExactly("id", "amount");
        assertThat(page.rows()).hasSize(2);
        assertThat(this.runner.resultColumns(queryId)).containsExactly("id", "amount");
        assertThat(this.runner.resultColumns("unknown")).isEmpty();
    }

    // [utest -> dsn~asynchronous-queries-with-expiring-results~1]
    @Test
    void givesAResentSubmissionTheSameQueryIdAndRefusesALoginItCannotKeep() throws ProviderException {
        aDatabaseThatRuns(2, 100);
        final String first = submit(analyst(password("analyst"), false), "k-1");
        assertThat(submit(analyst(password("analyst"), false), "k-1")).isEqualTo(first);
        assertThat(this.runner.submit(new GatewayStatement.SubmitQuery(READ, "k-2"), SESSION,
                analyst(Optional.empty(), false))).isInstanceOfSatisfying(GatewayAnswer.Refused.class,
                        refused -> assertThat(refused.message()).startsWith("E-SGC-149"));
        assertThat(this.runner.submit(new GatewayStatement.SubmitQuery(READ, "k-3"), SESSION,
                analyst(password("analyst"), true))).isInstanceOfSatisfying(GatewayAnswer.Refused.class,
                        refused -> assertThat(refused.sqlState()).isEqualTo("0A000"));
    }

    @Test
    void refusesASubmissionToAReferenceThatKeepsNoResults() {
        when(this.databases.tables("rewind-bank")).thenReturn(Optional.empty());
        assertThat(this.runner.submit(new GatewayStatement.SubmitQuery(READ, "k-1"), SESSION,
                analyst(password("analyst"), false))).isInstanceOfSatisfying(GatewayAnswer.Refused.class,
                        refused -> assertThat(refused.message()).startsWith("E-SGC-151"));
    }

    // [utest -> dsn~asynchronous-queries-with-expiring-results~1]
    @Test
    void showsAReadToItsLoginOnlyAndRefusesAnUnknownOneAlike() throws ProviderException {
        aDatabaseThatRuns(2, 100);
        final String queryId = submit(analyst(password("analyst"), false), "k-1");
        final ClientSessionAccess teller = analyst(password("teller"), false);
        final GatewayAnswer.Refused other = (GatewayAnswer.Refused) this.runner.status(
                new GatewayStatement.ShowQueryStatus(queryId), teller);
        final GatewayAnswer.Refused unknown = (GatewayAnswer.Refused) this.runner.status(
                new GatewayStatement.ShowQueryStatus("unknown"), teller);
        assertThat(other).isEqualTo(unknown);
        assertThat(other.sqlState()).isEqualTo("42501");
        assertThat(this.runner.result(new GatewayStatement.FetchQueryResult(queryId, 0, OptionalLong.of(1)), teller))
                .isEqualTo(other);
        assertThat(this.runner.cancel(new GatewayStatement.CancelQuery(queryId), teller)).isEqualTo(other);
    }

    @Test
    void failsAReadOverTheResultSizeAndDropsWhatItCreated() throws ProviderException {
        aDatabaseThatRuns(2, 5_000);
        final String queryId = submit(analyst(password("analyst"), false), "k-1");
        assertThat(this.reads.byId.get(queryId).read().state()).isEqualTo(LongReadState.FAILED);
        assertThat(this.reads.byId.get(queryId).read().progress().failure().sqlState()).isEqualTo("54000");
        verify(this.session).execute("drop");
        assertThat(this.runner.result(new GatewayStatement.FetchQueryResult(queryId, 0, OptionalLong.empty()),
                analyst(password("analyst"), false))).isInstanceOfSatisfying(GatewayAnswer.Refused.class,
                        refused -> assertThat(refused.message()).startsWith("E-SGC-152"));
    }

    @Test
    void failsAReadWithTheDatabasesErrorOrTheGatewaysTimeout() throws ProviderException {
        aDatabaseThatRuns(2, 100);
        when(this.session.execute("create")).thenThrow(new ProviderException("42501", "permission denied", null));
        final String refused = submit(analyst(password("analyst"), false), "k-1");
        assertThat(this.reads.byId.get(refused).read().progress().failure().sqlState()).isEqualTo("42501");

        doThrow(new ProviderException("57014", "canceling statement", null)).when(this.session).execute("create");
        final String timedOut = submit(analyst(password("analyst"), false), "k-2");
        assertThat(this.reads.byId.get(timedOut).read().progress().failure().message()).startsWith("E-SGC-146");

        doThrow(new IllegalStateException("broken")).when(this.session).execute("create");
        final String broken = submit(analyst(password("analyst"), false), "k-3");
        assertThat(this.reads.byId.get(broken).read().progress().failure().message()).startsWith("E-SGC-153");
    }

    @Test
    void answersAFetchTheDatabaseRefusesWithItsError() throws ProviderException {
        aDatabaseThatRuns(2, 100);
        final String queryId = submit(analyst(password("analyst"), false), "k-1");
        final ClientSessionAccess refusing = new ClientSessionAccess() {
            @Override
            public ClientSessionFacts facts(final java.util.Set<String> schemas) {
                return new ClientSessionFacts("analyst", false, java.util.Set.of());
            }

            @Override
            public Optional<LoginCredentials> keptLogin() {
                return password("analyst");
            }

            @Override
            public List<List<String>> rows(final String sql) throws ProviderException {
                throw new ProviderException("42501", "permission denied for schema sgc_results", null);
            }
        };
        assertThat(this.runner.result(new GatewayStatement.FetchQueryResult(queryId, 0, OptionalLong.empty()),
                refusing)).isEqualTo(new GatewayAnswer.Refused("42501", "permission denied for schema sgc_results"));
    }

    // [utest -> dsn~asynchronous-queries-with-expiring-results~1]
    @Test
    void cancelsAReadOnceAndKeepsAnEndedOne() throws ProviderException {
        aDatabaseThatRuns(2, 100);
        final String completed = submit(analyst(password("analyst"), false), "k-1");
        assertThat(((GatewayAnswer.Rows) this.runner.cancel(new GatewayStatement.CancelQuery(completed),
                analyst(password("analyst"), false))).rows()).containsExactly(List.of("completed"));
        final LongRead submitted = LongRead.submitted(new LongRead.Submission("q-9", "k-9", "analyst", "f", NOW));
        this.reads.byId.put("q-9", new StoredLongRead(submitted, "rewind-bank", List.of(), false));
        assertThat(((GatewayAnswer.Rows) this.runner.cancel(new GatewayStatement.CancelQuery("q-9"),
                analyst(password("analyst"), false))).rows()).containsExactly(List.of("cancelled"));
        verify(this.metrics).ended(LongReadState.CANCELLED, Duration.ZERO);
    }

    // [utest -> dsn~asynchronous-queries-with-expiring-results~1]
    @Test
    void failsALapsedReadExpiresAnOldResultAndDropsEndedResults() throws ProviderException {
        final LongRead running = LongRead.submitted(new LongRead.Submission("q-1", "k-1", "analyst", "f",
                NOW.minusSeconds(60))).started("gw-2", NOW.minusSeconds(50));
        final LongRead old = LongRead.submitted(new LongRead.Submission("q-2", "k-2", "analyst", "f",
                NOW.minus(Duration.ofHours(3)))).started("gw-1", NOW.minus(Duration.ofHours(3)))
                .completed(5, NOW.minus(Duration.ofHours(2)));
        this.reads.byId.put("q-1", new StoredLongRead(running, "rewind-bank", List.of(), false));
        this.reads.byId.put("q-2", new StoredLongRead(old, "rewind-bank", List.of("id"), false));
        this.reads.lapsed.add("q-1");
        when(this.databases.drop(eq("rewind-bank"), eq("sgc_results"), anyString())).thenReturn(true);
        this.runner.expire();
        assertThat(this.reads.byId.get("q-1").read().state()).isEqualTo(LongReadState.FAILED);
        assertThat(this.reads.byId.get("q-2").read().state()).isEqualTo(LongReadState.EXPIRED);
        assertThat(this.reads.byId.get("q-1").dropped()).isTrue();
        assertThat(this.reads.byId.get("q-2").dropped()).isTrue();
        verify(this.metrics).ended(LongReadState.FAILED, Duration.ofSeconds(50));
        verify(this.metrics).expired();
    }

    @Test
    void keepsAResultWhoseDropFailedForTheNextRun() throws ProviderException {
        final LongRead cancelled = LongRead.submitted(new LongRead.Submission("q-1", "k-1", "analyst", "f", NOW))
                .cancelled(NOW);
        this.reads.byId.put("q-1", new StoredLongRead(cancelled, "rewind-bank", List.of(), false));
        when(this.databases.drop(eq("rewind-bank"), eq("sgc_results"), anyString())).thenThrow(new ProviderException("08006", "x", null));
        this.runner.expire();
        assertThat(this.reads.byId.get("q-1").dropped()).isFalse();
    }

    @Test
    void renewsNoLeaseWhileItRunsNothing() {
        this.runner.renewLeases();
        assertThat(this.reads.renewed).isZero();
    }

    @Test
    void readsATokensExpiryAndRefusesAnUnreadableToken() {
        final String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"analyst\",\"exp\":1798275600}".getBytes(StandardCharsets.UTF_8));
        assertThat(LongReadRunnerUseCase.expiry("h." + payload + ".s")).isEqualTo(Instant.ofEpochSecond(1798275600));
        assertThat(LongReadRunnerUseCase.expiry("opaque")).isEqualTo(Instant.EPOCH);
        assertThat(LongReadRunnerUseCase.expiry("h.%%%.s")).isEqualTo(Instant.EPOCH);
        assertThat(LongReadRunnerUseCase.expiry("h.e30.s")).isEqualTo(Instant.EPOCH);
        assertThat(LongReadRunnerUseCase.keptLogin(Optional.of(new LoginCredentials.Token("analyst",
                net.skycomposer.sgc.identity.spi.AccessToken.of("h." + payload + ".s")))))
                .isEqualTo(new LongReadAdmission.KeptLogin.Token(Instant.ofEpochSecond(1798275600)));
    }

    @Test
    void doesNotStartARunWhoseReadWasCancelledMeanwhile() throws ProviderException {
        aDatabaseThatRuns(2, 100);
        this.reads.refuseSaves = true;
        submit(analyst(password("analyst"), false), "k-1");
        verify(this.session, never()).execute("create");
    }

    /** The table of long reads, in memory. */
    private static final class InMemoryReads implements LongReads {
        private final Map<String, StoredLongRead> byId = new HashMap<>();
        private final List<String> lapsed = new ArrayList<>();
        private int renewed;
        private boolean refuseSaves;

        @Override
        public LongReadAdmission.Admission admit(final String login, final String reference,
                final LongReadLease lease, final Function<List<LongRead>, LongReadAdmission.Admission> decide) {
            final LongReadAdmission.Admission decided = decide.apply(this.byId.values().stream()
                    .map(StoredLongRead::read).filter(read -> read.submission().login().equals(login)).toList());
            if (decided instanceof LongReadAdmission.Admission.Admitted(final LongRead read)) {
                this.byId.put(read.submission().queryId(), new StoredLongRead(read, reference, List.of(), false));
            }
            return decided;
        }

        @Override
        public Optional<StoredLongRead> find(final String queryId) {
            return Optional.ofNullable(this.byId.get(queryId));
        }

        @Override
        public boolean save(final LongRead read, final List<String> columns) {
            if (this.refuseSaves) {
                return false;
            }
            final StoredLongRead before = this.byId.get(read.submission().queryId());
            this.byId.put(read.submission().queryId(), new StoredLongRead(read, before.reference(),
                    columns.isEmpty() ? before.columns() : columns, before.dropped()));
            return true;
        }

        @Override
        public List<String> renew(final String instance, final Instant until,
                final java.util.Collection<String> running) {
            this.renewed++;
            return List.of();
        }

        @Override
        public List<StoredLongRead> lapsed(final Instant now) {
            return this.lapsed.stream().map(this.byId::get).toList();
        }

        @Override
        public List<StoredLongRead> completedBefore(final Instant before) {
            return this.byId.values().stream().filter(stored -> stored.read().state() == LongReadState.COMPLETED
                    && stored.read().progress().endedAt().isBefore(before)).toList();
        }

        @Override
        public List<StoredLongRead> undropped() {
            return this.byId.values().stream().filter(stored -> !stored.dropped() && stored.read().state().ended()
                    && stored.read().state() != LongReadState.COMPLETED).toList();
        }

        @Override
        public void dropped(final String queryId) {
            final StoredLongRead before = this.byId.get(queryId);
            this.byId.put(queryId, new StoredLongRead(before.read(), before.reference(), before.columns(), true));
        }
    }
}
