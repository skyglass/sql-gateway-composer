package net.skycomposer.sgc.gateway.intake.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.ResultColumn;
import net.skycomposer.sgc.database.spi.ResultRows;
import net.skycomposer.sgc.database.spi.SessionLease;
import net.skycomposer.sgc.database.spi.SessionRole;
import net.skycomposer.sgc.database.spi.StatementResult;
import net.skycomposer.sgc.gateway.intake.domain.ReadFloor;


/** The reads a session of the gateway's own protocol routes to an exclusive schema's databases (ADR-84). */
class NeutralSessionRoutingTest {
    private static final String REFERENCE = "rewind-bank";
    private static final String COPY = "rewind-bank-copy";
    private static final String READ = "SELECT count(*) FROM bank.transfers";
    private static final List<ResultColumn> COLUMNS = List.of(new ResultColumn("count", "BIGINT", "int8", 19, 0,
            false));

    private final ProviderSession reference = mock(ProviderSession.class);
    private final ProviderSession copy = mock(ProviderSession.class);
    private final SessionLease lease = mock(SessionLease.class);
    private final List<String> opened = new ArrayList<>();
    private final List<Boolean> afterWrites = new ArrayList<>();
    private final List<ReadFloor> floors = new ArrayList<>();
    private final List<OptionalLong> lags = new ArrayList<>();
    private String answering = COPY;
    private long boundary = 5;
    private final NeutralSession session;

    NeutralSessionRoutingTest() throws ProviderException {
        when(this.lease.end()).thenReturn(new CompletableFuture<GatewayAnswer.Refused>());
        when(this.copy.currentSchema()).thenReturn("public");
        final ReadRouter router = new ReadRouter() {
            @Override
            public Optional<StatementRouterUseCase.Plan> plan(final String sql, final String sessionSchema,
                    final boolean repeatable) {
                return sql.startsWith("SELECT") && repeatable
                        ? Optional.of(new StatementRouterUseCase.Plan("bank", REFERENCE, List.of(COPY, REFERENCE)))
                        : Optional.empty();
            }

            @Override
            public StatementRouterUseCase.Answer read(final StatementRouterUseCase.Plan plan,
                    final ReadFloor sessionFloor, final OptionalLong acceptedLag, final String role,
                    final boolean afterWrite, final StatementRouterUseCase.Reader reader) throws ProviderException {
                NeutralSessionRoutingTest.this.afterWrites.add(afterWrite);
                NeutralSessionRoutingTest.this.floors.add(sessionFloor);
                NeutralSessionRoutingTest.this.lags.add(acceptedLag);
                final String database = NeutralSessionRoutingTest.this.answering;
                return new StatementRouterUseCase.Answer(reader.read(database), database,
                        NeutralSessionRoutingTest.this.boundary);
            }
        };
        this.session = new NeutralSession(this.reference, this.lease, new CompletableFuture<>(),
                new NeutralSession.Decisions(NeutralSession.PASSES, SessionRole.of("teller"), NeutralSession.OwnStatements.NONE,
                        Optional.of(new LoginCredentials.Password("teller", new char[0])),
                        Optional.of(new NeutralSession.Reads(router, (database, login) -> {
                            this.opened.add(database);
                            return this.copy;
                        }))));
    }

    private static StatementResult rows(final int count, final boolean more) throws ProviderException {
        final ResultRows rows = mock(ResultRows.class);
        when(rows.columns()).thenReturn(COLUMNS);
        final List<List<Object>> fetched = new ArrayList<>();
        for (int row = 0; row < count; row++) {
            fetched.add(List.of((Object) (long) row));
        }
        when(rows.fetch(anyInt())).thenReturn(fetched).thenReturn(more ? List.of(List.of((Object) 9L)) : List.of());
        return new StatementResult.Rows(rows);
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void readsOnAReadOnlySessionOfTheClientsOwnLoginOnTheSubscriberAndNamesTheReadBoundary()
            throws ProviderException {
        final StatementResult result = rows(1, false);
        when(this.copy.execute(READ)).thenReturn(result);

        final NeutralResult first = this.session.execute(READ, 10);
        this.boundary = 6;
        final NeutralResult second = this.session.execute(READ, 10);

        assertThat(first).isInstanceOfSatisfying(NeutralResult.ResultSet.class,
                rows -> assertThat(rows.boundary()).hasValue(5));
        assertThat(second).isInstanceOfSatisfying(NeutralResult.ResultSet.class,
                rows -> assertThat(rows.boundary()).hasValue(6));
        assertThat(this.opened).containsExactly(COPY);
        verify(this.copy).setReadOnly(true);
        verify(this.reference, never()).execute(READ);
        assertThat(this.afterWrites).containsExactly(true, false);
        assertThat(this.floors.get(1).position()).isEqualTo(5);

        this.session.close();
        verify(this.copy).close();
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void readsOnTheReferenceWhenTheRouterChoosesItAndAfterAWriteRaisesTheFloorFirst() throws ProviderException {
        this.answering = REFERENCE;
        final StatementResult result = rows(1, false);
        when(this.reference.execute(READ)).thenReturn(result);
        when(this.reference.execute("INSERT INTO bank.transfers VALUES (1)"))
                .thenReturn(new StatementResult.UpdateCount(1));
        this.session.acceptReadLag(OptionalLong.of(2));

        this.session.execute(READ, 10);
        this.session.execute("INSERT INTO bank.transfers VALUES (1)", 10);
        this.session.execute(READ, 10);

        assertThat(this.opened).isEmpty();
        assertThat(this.afterWrites).containsExactly(true, true);
        assertThat(this.lags).containsOnly(OptionalLong.of(2));
        assertThat(this.session.attributes()).containsEntry(NeutralSession.MAX_READ_LAG_TRANSACTIONS, 2L);
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void routesNoReadInsideAnExplicitTransaction() throws ProviderException {
        final StatementResult result = rows(1, false);
        when(this.reference.execute(READ)).thenReturn(result);
        this.session.setAttributes(Optional.of(false), Optional.empty(), Optional.empty());

        this.session.execute(READ, 10);

        assertThat(this.afterWrites).isEmpty();
        verify(this.reference).execute(READ);
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void closesASubscriberSessionThatRefusesToBeReadOnly() throws ProviderException {
        doThrow(new ProviderException("25001", "cannot set read only", null)).when(this.copy).setReadOnly(true);

        final ProviderException refused = catchThrowableOfType(ProviderException.class,
                () -> this.session.execute(READ, 10));

        assertThat(refused.sqlState()).isEqualTo("25001");
        verify(this.copy).close();
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void keepsALongResultOnItsSubscriberAndRefusesTheNextReadThereUntilTheResultCloses() throws ProviderException {
        final StatementResult open2 = rows(2, true);
        final StatementResult closed = rows(1, false);
        when(this.copy.execute(READ)).thenReturn(open2, closed);

        final NeutralResult open = this.session.execute(READ, 2);
        assertThat(open).isInstanceOfSatisfying(NeutralResult.ResultSet.class, rows -> assertThat(rows.more()).isTrue());
        final int handle = ((NeutralResult.ResultSet) open).handle();

        final ProviderException busy = catchThrowableOfType(ProviderException.class,
                () -> this.session.execute(READ, 2));
        assertThat(busy.sqlState()).isEqualTo("55000");

        this.session.closeResult(handle);
        assertThat(this.session.execute(READ, 2)).isInstanceOf(NeutralResult.ResultSet.class);
    }
}
