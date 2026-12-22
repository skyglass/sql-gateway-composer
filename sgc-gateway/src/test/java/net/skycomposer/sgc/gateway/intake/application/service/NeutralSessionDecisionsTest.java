package net.skycomposer.sgc.gateway.intake.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.ClientStatement;
import net.skycomposer.sgc.database.spi.ClientStatements;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.ResultColumn;
import net.skycomposer.sgc.database.spi.SessionLease;
import net.skycomposer.sgc.database.spi.SessionRole;
import net.skycomposer.sgc.database.spi.SessionSearchPath;
import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.database.spi.StatementResult;

/**
 * A WebSocket session asks the gateway's decisions before each statement, commit, and rollback, as PostgreSQL's wire
 * protocol does, and answers what they decide.
 */
class NeutralSessionDecisionsTest {
    private static final String WRITE = "/* sgc: async */ INSERT INTO transfers.transfer VALUES (1)";
    private static final String WARNING = "W-SGC-96: The gateway took the write into its write log.";

    private final ProviderSession provider = mock(ProviderSession.class);
    private final SessionLease lease = mock(SessionLease.class);
    private final Decisions decisions = new Decisions();
    private final NeutralSession session;

    NeutralSessionDecisionsTest() throws ProviderException {
        when(this.lease.end()).thenReturn(new CompletableFuture<>());
        when(this.provider.currentSchema()).thenReturn("transfers");
        this.session = new NeutralSession(this.provider, this.lease, new CompletableFuture<>(),
                new NeutralSession.Decisions(this.decisions, SessionRole.of("teller")));
    }

    // [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
    @Test
    void handsTheProvidersSettingsToTheDecisionsAndNoneWhenTheDatabaseCannotTell() throws ProviderException {
        final SessionSettings utc = SessionSettings.of(java.util.Map.of("TimeZone", "UTC"));
        when(this.provider.settings()).thenReturn(utc).thenThrow(new ProviderException("08006", "gone", null));
        when(this.provider.execute("SELECT 1")).thenReturn(new StatementResult.UpdateCount(0));
        this.session.execute("SELECT 1", 10);
        this.session.execute("SELECT 1", 10);
        assertThat(this.decisions.settings).containsExactly(utc, SessionSettings.none());
    }

    // [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
    @Test
    void theGatewaysOwnStatementsSeeTheSessionsLoginAndSettings() throws ProviderException {
        final SessionSettings utc = SessionSettings.of(java.util.Map.of("TimeZone", "UTC"));
        when(this.provider.settings()).thenReturn(utc);
        final List<String> seen = new ArrayList<>();
        final NeutralSession own = new NeutralSession(this.provider, this.lease, new CompletableFuture<>(),
                new NeutralSession.Decisions(this.decisions, SessionRole.of("teller"), (statement, schema, access) -> {
                    seen.add(access.login().orElseThrow() + " " + access.settings().text());
                    return Optional.of(new GatewayAnswer.Rows(List.of("route"), List.of(List.of("REPLICATE")),
                            "SELECT 1"));
                }, Optional.empty()));
        own.execute("/* sgc: preview */ INSERT INTO bank.t VALUES (now())", 10);
        assertThat(seen).containsExactly("teller TimeZone=UTC");
    }

    // [utest -> dsn~write-mode-chosen-per-transaction~1]
    @Test
    void passesAStatementTheGatewayLetsThroughWithTheSessionsSearchPathAndRole() throws ProviderException {
        when(this.provider.execute("SELECT 1")).thenReturn(new StatementResult.UpdateCount(0));
        this.session.execute("SELECT 1", 10);
        final Decided asked = this.decisions.asked.getFirst();
        assertThat(asked.statement()).isEqualTo(ClientStatement.unbound("SELECT 1", ClientStatement.Transaction.NONE));
        assertThat(asked.searchPath()).isEqualTo(SessionSearchPath.of("transfers"));
        assertThat(asked.role()).isEqualTo(SessionRole.of("teller"));
        verify(this.provider).execute("SELECT 1");
    }

    // [utest -> dsn~write-mode-chosen-per-transaction~1]
    @Test
    void answersAnAcceptedWriteWithNoRowsAndGivesItsWarningOnce() throws ProviderException {
        this.decisions.answers(new GatewayAnswer.Accepted("INSERT 0 0", WARNING));
        assertThat(this.session.execute(WRITE, 10)).isEqualTo(new NeutralResult.RowCount(0));
        verify(this.provider, never()).execute(anyString());
        assertThat(this.session.warnings()).containsExactly(WARNING);
        assertThat(this.session.warnings()).isEmpty();
    }

    @Test
    void givesTheDeadLettersTheDecisionsNoticedWithTheWarnings() {
        this.decisions.notices.add("W-SGC-97: dead letter");
        assertThat(this.session.warnings()).containsExactly("W-SGC-97: dead letter");
    }

    @Test
    void asksAgainWithTheParametersWhenTheGatewayDefersAPreparedStatement() throws ProviderException {
        final ProviderSession.PreparedStatement prepared = mock(ProviderSession.PreparedStatement.class);
        when(this.provider.prepare(WRITE)).thenReturn(prepared);
        final int handle = this.session.prepare(WRITE);
        this.decisions.answers(new GatewayAnswer.Deferred(), new GatewayAnswer.Accepted("INSERT 0 0", ""));
        assertThat(this.session.executePrepared(handle, List.of(Arrays.asList(7, null)), 10))
                .isEqualTo(new NeutralResult.RowCount(0));
        assertThat(this.decisions.asked.get(1).statement().parameters()).contains(Arrays.asList("7", null));
        assertThat(this.session.warnings()).isEmpty();
        verify(prepared, never()).execute(List.of(7));
    }

    @Test
    void runsADeferredStatementOnTheDatabaseWhenItPassesAsItRuns() throws ProviderException {
        this.decisions.answers(new GatewayAnswer.Deferred(), new GatewayAnswer.Deferred());
        when(this.provider.execute(WRITE)).thenReturn(new StatementResult.UpdateCount(1));
        assertThat(this.session.execute(WRITE, 10)).isEqualTo(new NeutralResult.RowCount(1));
    }

    @Test
    void refusesAStatementAndIgnoresTheTransactionUntilItEnds() throws ProviderException {
        this.session.setAttributes(Optional.of(false), Optional.empty(), Optional.empty());
        this.decisions.answers(new GatewayAnswer.Refused("25P02", "E-SGC-91: refused"));
        assertThatThrownBy(() -> this.session.execute(WRITE, 10)).isInstanceOf(ProviderException.class)
                .hasMessageContaining("E-SGC-91");
        when(this.provider.execute("SELECT 1")).thenReturn(new StatementResult.UpdateCount(0));
        this.session.execute("SELECT 1", 10);
        assertThat(this.decisions.asked.getLast().statement().transaction())
                .isEqualTo(ClientStatement.Transaction.FAILED);
        this.session.rollback();
        this.session.execute("SELECT 1", 10);
        assertThat(this.decisions.asked.getLast().statement().transaction())
                .isEqualTo(ClientStatement.Transaction.OPEN);
    }

    @Test
    void failsTheOpenTransactionWhenTheDatabaseRefusesAStatement() throws ProviderException {
        this.session.setAttributes(Optional.of(false), Optional.empty(), Optional.empty());
        when(this.provider.execute("BAD")).thenThrow(new ProviderException("42601", "syntax", null));
        assertThatThrownBy(() -> this.session.execute("BAD", 10)).isInstanceOf(ProviderException.class);
        this.session.commit();
        assertThat(this.decisions.asked.getLast().statement())
                .isEqualTo(ClientStatement.unbound("COMMIT", ClientStatement.Transaction.FAILED));
    }

    // [utest -> dsn~write-mode-chosen-per-transaction~1]
    @Test
    void endsTheDatabasesTransactionBeforeAnsweringACommitThatHeldWrites() throws ProviderException {
        this.session.setAttributes(Optional.of(false), Optional.empty(), Optional.empty());
        this.decisions.answers(new GatewayAnswer.Deferred(), new GatewayAnswer.EndsTransaction("COMMIT",
                new GatewayAnswer.Accepted("COMMIT", WARNING)));
        this.session.commit();
        verify(this.provider, times(1)).commit();
        verify(this.lease, times(2)).inTransaction(false);
        assertThat(this.session.warnings()).containsExactly(WARNING);
    }

    @Test
    void rollsTheDatabasesTransactionBackWhenTheEndOfAHeldTransactionIsRefused() throws ProviderException {
        this.session.setAttributes(Optional.of(false), Optional.empty(), Optional.empty());
        this.decisions.answers(new GatewayAnswer.Deferred(), new GatewayAnswer.EndsTransaction("ROLLBACK",
                new GatewayAnswer.Refused("57014", "W-SGC-98: deadline")));
        assertThatThrownBy(this.session::commit).isInstanceOf(ProviderException.class)
                .hasMessageContaining("W-SGC-98");
        verify(this.provider).rollback();
        verify(this.provider, never()).commit();
    }

    @Test
    void runsTheStatementsOfABatchThatPassTogetherAndAnswersTheOthers() throws ProviderException {
        this.decisions.answers(Optional.empty(), Optional.of(new GatewayAnswer.Accepted("INSERT 0 0", WARNING)),
                Optional.empty());
        when(this.provider.executeBatch(List.of("A"))).thenReturn(new long[] {1});
        when(this.provider.executeBatch(List.of("C"))).thenReturn(new long[] {2});
        assertThat(this.session.executeBatch(List.of("A", WRITE, "C")))
                .isEqualTo(new NeutralResult.RowCounts(List.of(1L, 0L, 2L)));
        assertThat(this.session.warnings()).containsExactly(WARNING);
    }

    @Test
    void runsThePreparedRunsThatPassTogetherAndAnswersTheOthers() throws ProviderException {
        final ProviderSession.PreparedStatement prepared = mock(ProviderSession.PreparedStatement.class);
        when(this.provider.prepare(WRITE)).thenReturn(prepared);
        final int handle = this.session.prepare(WRITE);
        this.decisions.answers(Optional.empty(), Optional.of(new GatewayAnswer.Accepted("INSERT 0 0", "")));
        when(prepared.executeBatch(List.of(List.of(1)))).thenReturn(new long[] {1});
        assertThat(this.session.executePrepared(handle, List.of(List.of(1), List.of(2)), 10))
                .isEqualTo(new NeutralResult.RowCounts(List.of(1L, 0L)));
    }

    @Test
    void runsAPreparedStatementThatPassesOnTheDatabase() throws ProviderException {
        final ProviderSession.PreparedStatement prepared = mock(ProviderSession.PreparedStatement.class);
        when(this.provider.prepare("SELECT ?")).thenReturn(prepared);
        when(prepared.execute(List.of(1))).thenReturn(new StatementResult.UpdateCount(3));
        final int handle = this.session.prepare("SELECT ?");
        assertThat(this.session.executePrepared(handle, List.of(List.of(1)), 10))
                .isEqualTo(new NeutralResult.RowCount(3));
    }

    @Test
    void answersACompletedCommandWithNoRowsAndRowsOfTheGatewayAsText() throws ProviderException {
        this.decisions.answers(new GatewayAnswer.Completed("SET"),
                new GatewayAnswer.Rows(List.of("state"), List.of(List.of("applied")), "SHOW"));
        assertThat(this.session.execute("SET x = 1", 10)).isEqualTo(new NeutralResult.RowCount(0));
        assertThat(this.session.execute("SHOW GATEWAY OUTCOME 'k'", 10)).isEqualTo(new NeutralResult.ResultSet(0,
                List.of(new ResultColumn("state", "VARCHAR", "text", 0, 0, true)), List.of(List.of("applied")),
                false));
    }

    @Test
    void readsTheSearchPathOnceAndAgainAfterTheSessionSetSomething() throws ProviderException {
        when(this.provider.execute(anyString())).thenReturn(new StatementResult.UpdateCount(0));
        this.session.execute("SELECT 1", 10);
        this.session.execute("SELECT 2", 10);
        verify(this.provider, times(1)).currentSchema();
        this.session.execute("SET search_path TO accounts", 10);
        this.session.execute("SELECT 3", 10);
        verify(this.provider, times(2)).currentSchema();
    }

    @Test
    void decidesWithoutASchemaWhenTheProviderHasNone() throws ProviderException {
        when(this.provider.currentSchema()).thenThrow(new ProviderException("0A000", "no schema", null));
        when(this.provider.execute("SELECT 1")).thenReturn(new StatementResult.UpdateCount(0));
        this.session.execute("SELECT 1", 10);
        assertThat(this.decisions.asked.getFirst().searchPath()).isEqualTo(SessionSearchPath.of(""));
    }

    @Test
    void takesTheSchemaTheClientSetAsTheSearchPath() throws ProviderException {
        when(this.provider.execute("SELECT 1")).thenReturn(new StatementResult.UpdateCount(0));
        this.session.setAttributes(Optional.empty(), Optional.of("accounts"), Optional.empty());
        this.session.execute("SELECT 1", 10);
        assertThat(this.decisions.asked.getFirst().searchPath()).isEqualTo(SessionSearchPath.of("accounts"));
    }

    @Test
    void commitsThroughTheDecisionsWhenTheClientSwitchesAutocommitOn() throws ProviderException {
        this.session.setAttributes(Optional.of(false), Optional.empty(), Optional.empty());
        this.session.setAttributes(Optional.of(true), Optional.empty(), Optional.empty());
        assertThat(this.decisions.asked.getLast().statement())
                .isEqualTo(ClientStatement.unbound("COMMIT", ClientStatement.Transaction.OPEN));
        verify(this.provider).commit();
    }

    @Test
    void tellsTheDecisionsOfARollback() throws ProviderException {
        this.session.rollback();
        assertThat(this.decisions.asked.getLast().statement().sql()).isEqualTo("ROLLBACK");
        verify(this.provider).rollback();
    }

    // [utest -> dsn~write-mode-chosen-per-transaction~1]
    @Test
    void decidesAsAnUncertainRoleAfterTheSessionSetItsRoleUntilItResetsIt() throws ProviderException {
        when(this.provider.execute(anyString())).thenReturn(new StatementResult.UpdateCount(0));
        this.session.execute("SET ROLE auditor", 10);
        this.session.execute(WRITE, 10);
        assertThat(this.decisions.asked.getLast().role()).isEqualTo(SessionRole.of("teller").uncertain());
        this.session.execute("RESET ROLE", 10);
        this.session.execute(WRITE, 10);
        assertThat(this.decisions.asked.getLast().role()).isEqualTo(SessionRole.of("teller"));
        this.session.execute("SET ROLE NONE", 10);
        this.session.execute(WRITE, 10);
        assertThat(this.decisions.asked.getLast().role()).isEqualTo(SessionRole.of("teller"));
    }

    @Test
    void keepsTheRoleUncertainAfterASetAuthorizationUntilItIsReset() throws ProviderException {
        when(this.provider.execute(anyString())).thenReturn(new StatementResult.UpdateCount(0));
        this.session.execute("SET SESSION AUTHORIZATION auditor", 10);
        this.session.execute("RESET ROLE", 10);
        this.session.execute(WRITE, 10);
        assertThat(this.decisions.asked.getLast().role().changed()).isTrue();
        this.session.execute("RESET SESSION AUTHORIZATION", 10);
        this.session.execute(WRITE, 10);
        assertThat(this.decisions.asked.getLast().role().changed()).isFalse();
    }

    @Test
    void keepsALocalRoleUncertainUntilTheTransactionEnds() throws ProviderException {
        when(this.provider.execute(anyString())).thenReturn(new StatementResult.UpdateCount(0));
        this.session.setAttributes(Optional.of(false), Optional.empty(), Optional.empty());
        this.session.execute("SET LOCAL ROLE auditor", 10);
        this.session.execute(WRITE, 10);
        assertThat(this.decisions.asked.getLast().role().changed()).isTrue();
        this.session.commit();
        this.session.execute(WRITE, 10);
        assertThat(this.decisions.asked.getLast().role().changed()).isFalse();
    }

    @Test
    void notesARoleChangeInAnyStatementOfABatch() throws ProviderException {
        when(this.provider.executeBatch(List.of("SELECT 1", "SET ROLE auditor"))).thenReturn(new long[] {0, 0});
        when(this.provider.execute(WRITE)).thenReturn(new StatementResult.UpdateCount(1));
        this.session.executeBatch(List.of("SELECT 1", "SET ROLE auditor"));
        this.session.execute(WRITE, 10);
        assertThat(this.decisions.asked.getLast().role().changed()).isTrue();
    }

    private record Decided(ClientStatement statement, SessionSearchPath searchPath, SessionRole role) {
    }

    /** Decisions that answer in turn what the test gives them, and pass everything else through. */
    private static final class Decisions implements ClientStatements {
        private final List<Decided> asked = new ArrayList<>();
        private final Deque<Optional<GatewayAnswer>> answers = new ArrayDeque<>();
        private final List<String> notices = new ArrayList<>();

        void answers(final GatewayAnswer... given) {
            Arrays.stream(given).map(Optional::of).forEach(this.answers::add);
        }

        @SafeVarargs
        final void answers(final Optional<GatewayAnswer>... given) {
            for (final Optional<GatewayAnswer> answer : given) {
                this.answers.add(answer);
            }
        }

        private final List<SessionSettings> settings = new ArrayList<>();

        @Override
        public Optional<GatewayAnswer> decide(final ClientStatement statement, final SessionSearchPath searchPath,
                final SessionRole role) {
            this.asked.add(new Decided(statement, searchPath, role));
            return this.answers.isEmpty() ? Optional.empty() : this.answers.poll();
        }

        @Override
        public Optional<GatewayAnswer> decide(final ClientStatement statement, final SessionSearchPath searchPath,
                final SessionRole role, final SessionSettings given) {
            this.settings.add(given);
            return decide(statement, searchPath, role);
        }

        @Override
        public List<String> notices() {
            final List<String> taken = List.copyOf(this.notices);
            this.notices.clear();
            return taken;
        }
    }
}
