package net.skycomposer.sgc.gateway.intake.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.database.spi.StatementKind;
import net.skycomposer.sgc.database.spi.StatementResult;
import net.skycomposer.sgc.database.spi.StatementTooComplexException;
import net.skycomposer.sgc.gateway.intake.application.port.ReadPositions;
import net.skycomposer.sgc.gateway.intake.application.port.SchemaConfigurations;
import net.skycomposer.sgc.gateway.intake.domain.ReadFloor;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;

class StatementRouterUseCaseTest {
    private static final String REFERENCE = "rewind-bank";
    private static final String COPY = "rewind-bank-copy";
    private static final String READ = "SELECT count(*) FROM bank.transfers";
    private static final StatementResult ROWS = new StatementResult.UpdateCount(3);

    private final Map<String, Long> applied = new HashMap<>();
    private final Map<String, ProviderException> unreadable = new HashMap<>();
    private final Map<String, ProviderException> refusing = new HashMap<>();
    private final List<String> readOn = new ArrayList<>();
    private long head;
    private StatementAnalysis analysis = new StatementAnalysis(StatementKind.READ,
            Set.of(RelationName.of("bank", "transfers")));
    private SchemaMode mode = SchemaMode.EXCLUSIVE_REPLICABLE;
    private Map<String, List<String>> declared = Map.of("bank", List.of(REFERENCE, COPY));
    private StatementRouterUseCase router;

    @BeforeEach
    void router() {
        final SchemaConfigurations configurations = mock(SchemaConfigurations.class);
        when(configurations.find(anySet())).thenAnswer(
                call -> Map.of("bank", new SchemaConfiguration("bank", this.mode, REFERENCE)));
        this.router = new StatementRouterUseCase(sql -> {
            if (sql.contains("deep")) {
                throw new StatementTooComplexException(100, 64);
            }
            return this.analysis;
        }, configurations, () -> this.declared, new ReadPositions() {
            @Override
            public long applied(final String database, final String schema) throws ProviderException {
                final ProviderException failure = StatementRouterUseCaseTest.this.unreadable.get(database);
                if (failure != null) {
                    throw failure;
                }
                return StatementRouterUseCaseTest.this.applied.getOrDefault(database, 0L);
            }

            @Override
            public long head(final String reference, final String schema) {
                return StatementRouterUseCaseTest.this.head;
            }
        }, REFERENCE, Duration.ofMillis(60));
        this.applied.put(REFERENCE, 5L);
        this.applied.put(COPY, 5L);
        this.head = 5;
    }

    private StatementResult reader(final String database) throws ProviderException {
        this.readOn.add(database);
        final ProviderException refusal = this.refusing.get(database);
        if (refusal != null) {
            throw refusal;
        }
        return ROWS;
    }

    private StatementRouterUseCase.Plan plan(final boolean repeatable) {
        return this.router.plan(READ, "public", repeatable).orElseThrow();
    }

    private StatementRouterUseCase.Answer read(final ReadFloor floor, final OptionalLong lag, final boolean afterWrite)
            throws ProviderException {
        return this.router.read(plan(true), floor, lag, "teller", afterWrite, this::reader);
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void plansAReadOfOneExclusiveSchemaOnItsSubscribersFirstAndOnTheReferenceAlone() {
        assertThat(plan(true).order()).containsExactly(COPY, REFERENCE);
        assertThat(plan(true).schema()).isEqualTo("bank");
        assertThat(plan(true).reference()).isEqualTo(REFERENCE);
        assertThat(plan(false).order()).containsExactly(REFERENCE);
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void plansNothingForAWriteATooComplexStatementOrAnotherKindOfSchema() {
        this.analysis = new StatementAnalysis(StatementKind.WRITE, Set.of(RelationName.of("bank", "transfers")));
        assertThat(this.router.plan("DELETE FROM bank.transfers", "public", true)).isEmpty();
        assertThat(this.router.plan("deep", "public", true)).isEmpty();
        this.analysis = new StatementAnalysis(StatementKind.READ,
                Set.of(RelationName.of("bank", "transfers"), RelationName.of("ledger", "entries")));
        assertThat(this.router.plan(READ, "public", true)).isEmpty();
        this.analysis = new StatementAnalysis(StatementKind.READ, Set.of(RelationName.of("bank", "transfers")));
        this.mode = SchemaMode.REPLICABLE;
        assertThat(this.router.plan(READ, "public", true)).isEmpty();
        this.mode = SchemaMode.EXCLUSIVE_REPLICABLE;
        this.declared = Map.of();
        assertThat(this.router.plan(READ, "public", true)).isEmpty();
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void readsOnACaughtUpSubscriberAndNamesItsAppliedPosition() throws ProviderException {
        final StatementRouterUseCase.Answer answer = read(ReadFloor.none().raisedTo(5), OptionalLong.empty(), false);

        assertThat(answer.database()).isEqualTo(COPY);
        assertThat(answer.boundary()).isEqualTo(5);
        assertThat(answer.result()).isSameAs(ROWS);
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void readsOnTheReferenceWhenTheSubscriberIsBehindTheSessionsFloor() throws ProviderException {
        this.applied.put(COPY, 4L);

        final StatementRouterUseCase.Answer answer = read(ReadFloor.none().raisedTo(5), OptionalLong.empty(), false);

        assertThat(answer.database()).isEqualTo(REFERENCE);
        assertThat(this.readOn).containsExactly(REFERENCE);
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void raisesTheFloorToTheReferencesPositionAfterAWrite() throws ProviderException {
        this.applied.put(REFERENCE, 6L);

        assertThat(read(ReadFloor.none(), OptionalLong.empty(), true).database()).isEqualTo(REFERENCE);
        assertThat(read(ReadFloor.none(), OptionalLong.empty(), false).database()).isEqualTo(COPY);
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void skipsADatabaseWhosePositionCannotBeRead() throws ProviderException {
        this.unreadable.put(COPY, new ProviderException("08006", "lost", null));

        assertThat(read(ReadFloor.none(), OptionalLong.empty(), false).database()).isEqualTo(REFERENCE);
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void readsAgainOnTheReferenceWhenTheSubscriberRefusesAndWarnsOncePerDatabaseRoleAndState()
            throws ProviderException {
        this.refusing.put(COPY, new ProviderException("42501", "permission denied", null));
        final List<String> warnings = new ArrayList<>();
        final Logger log = Logger.getLogger(StatementRouterUseCase.class.getName());
        final Handler capture = new Handler() {
            @Override
            public void publish(final LogRecord entry) {
                warnings.add(entry.getMessage());
            }

            @Override
            public void flush() {
                // nothing buffered
            }

            @Override
            public void close() {
                // nothing to release
            }
        };
        log.addHandler(capture);
        log.setUseParentHandlers(false);
        try {
            assertThat(read(ReadFloor.none(), OptionalLong.empty(), false).database()).isEqualTo(REFERENCE);
            assertThat(read(ReadFloor.none(), OptionalLong.empty(), false).database()).isEqualTo(REFERENCE);
        } finally {
            log.removeHandler(capture);
            log.setUseParentHandlers(true);
        }

        assertThat(this.readOn).containsExactly(COPY, REFERENCE, COPY, REFERENCE);
        assertThat(warnings).singleElement().asString().contains("W-SGC-186").contains(COPY).contains("teller")
                .contains("42501");
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void passesTheReferencesRefusalOn() {
        this.applied.put(COPY, 0L);
        this.refusing.put(REFERENCE, new ProviderException("42501", "permission denied", null));

        final ProviderException refused = catchThrowableOfType(ProviderException.class,
                () -> read(ReadFloor.none().raisedTo(5), OptionalLong.empty(), false));

        assertThat(refused.sqlState()).isEqualTo("42501");
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void refusesAReadNoDatabaseServesWithinItsAcceptedLagOnceTheWaitEnds() {
        this.head = 7;
        final long start = System.nanoTime();

        final ProviderException refused = catchThrowableOfType(ProviderException.class,
                () -> read(ReadFloor.none(), OptionalLong.of(0), false));

        assertThat(refused.sqlState()).isEqualTo("55000");
        assertThat(refused.getMessage()).contains("E-SGC-187").contains("bank").contains("maxReadLagTransactions");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(60));
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void answersOnceADatabaseCatchesUpWithinTheWait() throws ProviderException, InterruptedException {
        this.head = 7;
        this.unreadable.put(COPY, new ProviderException("08006", "lost", null));
        final Thread catchUp = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(20);
            } catch (final InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            this.applied.put(REFERENCE, 7L);
        });

        final StatementRouterUseCase.Answer answer = read(ReadFloor.none(), OptionalLong.of(0), false);

        assertThat(answer.database()).isEqualTo(REFERENCE);
        assertThat(answer.boundary()).isEqualTo(7);
        catchUp.join();
    }

    // [utest -> dsn~read-write-routing~1]
    @Test
    void refusesAWaitingReadWhenItsThreadIsInterrupted() {
        this.applied.put(REFERENCE, 0L);
        this.applied.put(COPY, 0L);
        Thread.currentThread().interrupt();

        final ProviderException refused = catchThrowableOfType(ProviderException.class,
                () -> read(ReadFloor.none().raisedTo(5), OptionalLong.empty(), false));

        assertThat(Thread.interrupted()).isTrue();
        assertThat(refused.sqlState()).isEqualTo("55000");
    }
}
