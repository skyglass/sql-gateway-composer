package net.skycomposer.sgc.gateway.intake.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.ClientStatement;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.gateway.intake.application.port.GatewayWriters;
import net.skycomposer.sgc.database.spi.SessionRole;
import net.skycomposer.sgc.database.spi.SessionSearchPath;
import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.database.spi.StatementKind;
import net.skycomposer.sgc.database.spi.StatementTooComplexException;
import net.skycomposer.sgc.database.spi.WritePinning;
import net.skycomposer.sgc.gateway.AsynchronousWrites;
import net.skycomposer.sgc.gateway.ClientGrants;
import net.skycomposer.sgc.gateway.IntakeChecks;
import net.skycomposer.sgc.gateway.intake.application.port.StatementGrammar;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.ClientTransaction;
import net.skycomposer.sgc.gateway.intake.domain.WriteMode;
import net.skycomposer.sgc.gateway.intake.domain.OwnAsynchronousWrites;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;

class StatementForwarderUseCaseTest {
    private final InMemorySchemaConfigurations configurations = new InMemorySchemaConfigurations(
            new SchemaConfiguration("accounts", SchemaMode.PASS_THROUGH, "rewind-bank"),
            new SchemaConfiguration("transfers", SchemaMode.BUFFERED, "rewind-bank"));
    private static final SessionSearchPath PUBLIC = SessionSearchPath.of("public");
    private final List<String> counted = new ArrayList<>();
    private final List<String> checked = new ArrayList<>();
    private Optional<GatewayAnswer.Refused> checkRefusal = Optional.empty();
    private Optional<GatewayAnswer.Refused> registrationRefusal = Optional.empty();
    private static final String ASYNC = "/* sgc: async */ any";
    private static final ClientSession SESSION = new ClientSession("rewind-bank", "public");
    private static final ClientStatement.Transaction NONE = ClientStatement.Transaction.NONE;
    private static final ClientStatement.Transaction OPEN = ClientStatement.Transaction.OPEN;
    private final List<AsynchronousWrites.AsynchronousTransaction> appended = new ArrayList<>();
    private GatewayAnswer logAnswer = new GatewayAnswer.Accepted("INSERT 0 0", "W-SGC-96: taken");
    private final List<String> awaitedApplies = new ArrayList<>();
    private boolean appliedInTime = true;
    private final List<String> awaitedOutcomes = new ArrayList<>();
    private Optional<AsynchronousWrites.Outcome> outcome = Optional.empty();
    private final AsynchronousWrites writes = new AsynchronousWrites() {
        @Override
        public Appended append(final AsynchronousTransaction logged) {
            StatementForwarderUseCaseTest.this.appended.add(logged);
            final GatewayAnswer answer = StatementForwarderUseCaseTest.this.logAnswer;
            final int position = StatementForwarderUseCaseTest.this.appended.size();
            return answer instanceof GatewayAnswer.Accepted
                    ? new AsynchronousWrites.Appended(answer, Optional.of("tx-" + position), position)
                    : new AsynchronousWrites.Appended(answer, Optional.empty());
        }

        @Override
        public Optional<Outcome> awaitOutcome(final String reference, final String schema, final long position,
                final Duration timeout) {
            StatementForwarderUseCaseTest.this.awaitedOutcomes.add(schema + "@" + position + " for " + timeout);
            return StatementForwarderUseCaseTest.this.outcome;
        }

        @Override
        public boolean awaitApplied(final String reference, final String schema, final long position,
                final Duration timeout) {
            StatementForwarderUseCaseTest.this.awaitedApplies.add(schema + "@" + position);
            return StatementForwarderUseCaseTest.this.appliedInTime;
        }
    };
    private ClientTransaction transaction = ClientTransaction.none();

    private static final SessionRole TELLER = SessionRole.of("teller");
    private Optional<GatewayAnswer.Refused> grantRefusal = Optional.empty();
    private final ClientGrants grants = (reference, schema, role, sql, analysis) -> {
        StatementForwarderUseCaseTest.this.checked.add("grants of " + role.login() + " on " + schema);
        return StatementForwarderUseCaseTest.this.grantRefusal;
    };

    private final IntakeChecks checks = new IntakeChecks() {
        @Override
        public Optional<GatewayAnswer.Refused> refusal(final String reference, final StatementAnalysis analysis,
                final SessionSearchPath searchPath) {
            StatementForwarderUseCaseTest.this.checked.add("checked on " + reference);
            return StatementForwarderUseCaseTest.this.checkRefusal;
        }

        @Override
        public Optional<GatewayAnswer.Refused> registrationRefusal(final String reference, final String schema) {
            StatementForwarderUseCaseTest.this.checked.add("registration of " + schema + " on " + reference);
            return StatementForwarderUseCaseTest.this.registrationRefusal;
        }

        @Override
        public GatewayAnswer.Refused tooComplex(final StatementTooComplexException tooComplex) {
            return new GatewayAnswer.Refused("54001", "E-SGC-89: deeper than " + tooComplex.limit());
        }

        @Override
        public void structuresChanged(final String reference, final Set<String> schemas) {
            StatementForwarderUseCaseTest.this.checked.add("forgot " + schemas + " on " + reference);
        }
    };

    private StatementForwarderUseCase forwarder(final String schema) {
        return forwarder(StatementKind.WRITE, schema);
    }

    private StatementForwarderUseCase forwarder(final StatementKind kind, final String schema) {
        return new StatementForwarderUseCase(
                sql -> new StatementAnalysis(kind, Set.of(RelationName.of(schema, "row"))),
                this.configurations, (route, schemas) -> schemas.forEach(name -> this.counted.add(route + " " + name)),
                this.checks, this.grants, this.writes, (reference, login, table, privileges) -> Optional.of(true),
                (rule, reference) -> this.counted.add("refused " + rule), "reference", Duration.ofMillis(200), Duration.ofMillis(300),
                Duration.ofMillis(100));
    }

    private static Optional<GatewayAnswer> admit(final StatementForwarderUseCase forwarder, final String sql,
            final ClientSession session, final SessionSearchPath searchPath) {
        return forwarder.admit(ClientStatement.unbound(sql, NONE), session, TELLER, searchPath, ClientTransaction.none())
                .answer();
    }

    /** Sends a statement of the session's transaction as it arrives, and keeps the transaction afterwards. */
    private Optional<GatewayAnswer> arrives(final StatementForwarderUseCase forwarder, final String sql,
            final ClientStatement.Transaction status) {
        final StatementForwarderUseCase.Decided decided = forwarder.admit(ClientStatement.unbound(sql, status), SESSION,
                TELLER, PUBLIC, this.transaction);
        this.transaction = decided.transaction();
        return decided.answer();
    }

    /** Runs a deferred statement of the session's transaction, and keeps the transaction afterwards. */
    private GatewayAnswer runs(final StatementForwarderUseCase forwarder, final String sql, final List<String> values,
            final ClientStatement.Transaction status) {
        final StatementForwarderUseCase.Decided decided = forwarder.buffer(ClientStatement.bound(sql, values, status),
                SESSION, TELLER, PUBLIC, this.transaction);
        this.transaction = decided.transaction();
        return decided.answer().orElseThrow();
    }

    @Test
    void aStatementOnAPassThroughSchemaOrOneWithoutConfigurationPassesOnTheSessionsReference() {
        assertThat(admit(forwarder("accounts"), "any", new ClientSession("rewind-bank", "public"), PUBLIC)).isEmpty();
        assertThat(admit(forwarder("reporting"), "any", new ClientSession("rewind-bank", "public"), PUBLIC)).isEmpty();
        assertThat(this.counted).containsExactly("PASS_THROUGH accounts", "PASS_THROUGH reporting");
    }

    @Test
    void anAsynchronousWriteToABufferedSchemaIsCheckedDeferredAndCountedUnderItsRoute() {
        assertThat(admit(forwarder("transfers"), ASYNC, SESSION, PUBLIC)).containsInstanceOf(GatewayAnswer.Deferred.class);
        assertThat(this.counted).containsExactly("BUFFER transfers");
        assertThat(this.checked).containsExactly("checked on rewind-bank", "grants of teller on transfers");
        assertThat(this.appended).isEmpty();
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void aDeferredAsynchronousWriteIsAppendedWithItsValuesKeyAndSearchPathWhenItRuns() {
        final String keyed = "/* sgc: async key='pay-4711' */ any";
        assertThat(runs(forwarder("transfers"), keyed, Arrays.asList("7", null), NONE))
                .isEqualTo(new GatewayAnswer.Accepted("INSERT 0 0", "W-SGC-96: taken"));
        assertThat(this.appended).containsExactly(new AsynchronousWrites.AsynchronousTransaction("rewind-bank",
                "transfers", List.of(new AsynchronousWrites.Write(keyed, Arrays.asList("7", null))),
                Optional.of("pay-4711"), PUBLIC, TELLER.login()));
    }

    // [utest -> dsn~write-mode-chosen-per-transaction~1]
    @Test
    void theAsynchronousWritesOfATransactionAreHeldAndLoggedAsOneTransactionAtItsCommit() {
        final StatementForwarderUseCase forwarder = forwarder("transfers");
        final String keyed = "/* sgc: async key='pay-4711' */ INSERT 7";
        assertThat(arrives(forwarder, "BEGIN", NONE)).isEmpty();
        assertThat(arrives(forwarder, keyed, OPEN)).containsInstanceOf(GatewayAnswer.Deferred.class);
        assertThat(runs(forwarder, keyed, List.of("7"), OPEN)).isEqualTo(new GatewayAnswer.Accepted("INSERT 0 0", ""));
        assertThat(arrives(forwarder, "INSERT 8", OPEN)).containsInstanceOf(GatewayAnswer.Deferred.class);
        assertThat(runs(forwarder, "INSERT 8", List.of("8"), OPEN)).isEqualTo(new GatewayAnswer.Accepted("INSERT 0 0", ""));
        assertThat(this.appended).isEmpty();
        assertThat(arrives(forwarder, "COMMIT", OPEN)).containsInstanceOf(GatewayAnswer.Deferred.class);
        assertThat(runs(forwarder, "COMMIT", List.of(), OPEN)).isEqualTo(new GatewayAnswer.EndsTransaction("COMMIT",
                new GatewayAnswer.Accepted("COMMIT", "W-SGC-96: taken")));
        assertThat(this.appended).containsExactly(new AsynchronousWrites.AsynchronousTransaction("rewind-bank",
                "transfers", List.of(new AsynchronousWrites.Write(keyed, List.of("7")),
                        new AsynchronousWrites.Write("INSERT 8", List.of("8"))),
                Optional.of("pay-4711"), PUBLIC, TELLER.login()));
        assertThat(this.transaction).isEqualTo(ClientTransaction.none());
    }

    // [utest -> dsn~write-mode-chosen-per-transaction~1]
    @Test
    void aWriteWithTheOtherModeIsRefusedAndTheTransactionIsRolledBackAtItsCommit() {
        final StatementForwarderUseCase forwarder = forwarder("transfers");
        arrives(forwarder, ASYNC, OPEN);
        runs(forwarder, ASYNC, List.of(), OPEN);
        assertThat(arrives(forwarder, "/* sgc: sync */ any", OPEN)).hasValueSatisfying(refused -> assertThat(refused)
                .isInstanceOfSatisfying(GatewayAnswer.Refused.class, refusal -> {
                    assertThat(refusal.sqlState()).isEqualTo("25000");
                    assertThat(refusal.message()).startsWith("E-SGC-94:").contains("asynchronous", "synchronous");
                }));
        assertThat(arrives(forwarder, "any", OPEN)).hasValueSatisfying(refused -> assertThat(refused)
                .isInstanceOfSatisfying(GatewayAnswer.Refused.class,
                        refusal -> assertThat(refusal.message()).startsWith("E-SGC-109:")));
        assertThat(arrives(forwarder, "COMMIT", OPEN)).containsInstanceOf(GatewayAnswer.Deferred.class);
        assertThat(runs(forwarder, "COMMIT", List.of(), OPEN)).isEqualTo(new GatewayAnswer.EndsTransaction(
                "ROLLBACK", new GatewayAnswer.Completed("ROLLBACK")));
        assertThat(this.appended).isEmpty();
    }

    @Test
    void aRollbackDropsTheHeldWritesAndATransactionWithoutAsynchronousWritesPassesThrough() {
        final StatementForwarderUseCase forwarder = forwarder("transfers");
        arrives(forwarder, ASYNC, OPEN);
        runs(forwarder, ASYNC, List.of(), OPEN);
        assertThat(arrives(forwarder, "ROLLBACK", OPEN)).isEmpty();
        assertThat(this.transaction.held()).isEmpty();
        assertThat(arrives(forwarder, "any", OPEN)).isEmpty();
        assertThat(arrives(forwarder, "COMMIT", OPEN)).isEmpty();
        assertThat(this.appended).isEmpty();
    }

    @Test
    void theSessionsSettingsChooseTheModeAndTheKeyOfWritesWithoutMarker() {
        final StatementForwarderUseCase forwarder = forwarder("transfers");
        assertThat(arrives(forwarder, "SET sgc.write_mode = 'async'", NONE)).isEmpty();
        assertThat(arrives(forwarder, "any", NONE)).containsInstanceOf(GatewayAnswer.Deferred.class);
        runs(forwarder, "any", List.of(), NONE);
        assertThat(arrives(forwarder, "SET LOCAL sgc.idempotency_key = 'pay-4712'", OPEN)).isEmpty();
        arrives(forwarder, "any", OPEN);
        runs(forwarder, "any", List.of(), OPEN);
        arrives(forwarder, "COMMIT", OPEN);
        runs(forwarder, "COMMIT", List.of(), OPEN);
        assertThat(this.appended).extracting(AsynchronousWrites.AsynchronousTransaction::idempotencyKey)
                .containsExactly(Optional.empty(), Optional.of("pay-4712"));
        assertThat(arrives(forwarder, "RESET sgc.write_mode", NONE)).isEmpty();
        assertThat(arrives(forwarder, "any", NONE)).isEmpty();
    }

    @Test
    void aWriteModeSettingThatIsNeitherAsyncNorSyncIsRefused() {
        assertThat(arrives(forwarder("transfers"), "SET sgc.write_mode TO later", NONE)).contains(
                new GatewayAnswer.Refused("22023", "E-SGC-112: sgc.write_mode cannot be 'later'. Set it to 'async' "
                        + "or 'sync'."));
    }

    @Test
    void anAsynchronousTransactionHasNoSavepointsAndWritesIntoOneSchemaOnly() {
        arrives(forwarder("transfers"), ASYNC, OPEN);
        runs(forwarder("transfers"), ASYNC, List.of(), OPEN);
        assertThat(arrives(forwarder("transfers"), "SAVEPOINT before", OPEN)).hasValueSatisfying(refused -> assertThat(
                ((GatewayAnswer.Refused) refused).message()).startsWith("E-SGC-111:"));
        this.transaction = ClientTransaction.none();
        arrives(forwarder("transfers"), ASYNC, OPEN);
        runs(forwarder("transfers"), ASYNC, List.of(), OPEN);
        arrives(forwarder("reporting"), ASYNC, OPEN);
        assertThat(runs(forwarder("reporting"), ASYNC, List.of(), OPEN)).isInstanceOfSatisfying(
                GatewayAnswer.Refused.class, refused -> assertThat(refused.message()).startsWith("E-SGC-110:"));
    }

    @Test
    void aCommitWhoseTransactionTheWriteLogRefusesRollsBack() {
        this.logAnswer = new GatewayAnswer.Refused("58000", "E-SGC-105: lost");
        arrives(forwarder("transfers"), ASYNC, OPEN);
        runs(forwarder("transfers"), ASYNC, List.of(), OPEN);
        arrives(forwarder("transfers"), "COMMIT", OPEN);
        assertThat(runs(forwarder("transfers"), "COMMIT", List.of(), OPEN)).isEqualTo(
                new GatewayAnswer.EndsTransaction("ROLLBACK", new GatewayAnswer.Refused("58000", "E-SGC-105: lost")));
    }

    // [utest -> dsn~write-mode-chosen-per-transaction~1]
    @Test
    void anAsynchronousWriteHeldWhenItRunsChoosesTheTransactionsModeAlsoWhenItArrivedBeforeItsBegin() {
        final StatementForwarderUseCase forwarder = forwarder("transfers");
        arrives(forwarder, ASYNC, NONE);
        runs(forwarder, ASYNC, List.of(), OPEN);
        assertThat(arrives(forwarder, "/* sgc: sync */ any", OPEN)).hasValueSatisfying(refused -> assertThat(refused)
                .isInstanceOfSatisfying(GatewayAnswer.Refused.class,
                        refusal -> assertThat(refusal.message()).startsWith("E-SGC-94:")));
    }

    @Test
    void theBoundValuesOfADeferredWriteAreCheckedWhenItRuns() {
        this.checkRefusal = Optional.of(new GatewayAnswer.Refused("22P02", "E-SGC-92: not a number"));
        assertThat(runs(forwarder("transfers"), ASYNC, List.of("eleven"), NONE))
                .isEqualTo(new GatewayAnswer.Refused("22P02", "E-SGC-92: not a number"));
        assertThat(this.appended).isEmpty();
        this.checked.clear();
        this.checkRefusal = Optional.empty();
        runs(forwarder("transfers"), ASYNC, List.of(), NONE);
        assertThat(this.checked).containsExactly("grants of teller on transfers");
        assertThat(this.appended).hasSize(1);
    }

    @Test
    void anAsynchronousTransactionInTheWriteLogIsRememberedWithItsId() {
        final StatementForwarderUseCase forwarder = forwarder("transfers");
        assertThat(forwarder.buffer(ClientStatement.bound(ASYNC, List.of(), NONE), SESSION, TELLER, PUBLIC,
                ClientTransaction.none()).written()).contains("tx-1");
        this.logAnswer = new GatewayAnswer.Refused("58000", "E-SGC-105: lost");
        assertThat(forwarder.buffer(ClientStatement.bound(ASYNC, List.of(), NONE), SESSION, TELLER, PUBLIC,
                ClientTransaction.none()).written()).isEmpty();
    }

    @Test
    void aPreparedWriteWhoseRouteChangedIsRefusedWhenItRuns() {
        assertThat(runs(forwarder("transfers"), "any", List.of(), NONE))
                .isInstanceOfSatisfying(GatewayAnswer.Refused.class,
                        refused -> assertThat(refused.message()).startsWith("E-SGC-108:"));
        assertThat(this.appended).isEmpty();
    }

    @Test
    void aBufferedWriteThatTheIntakeChecksRefuseGetsTheirAnswer() {
        this.checkRefusal = Optional.of(new GatewayAnswer.Refused("42703", "E-SGC-86: no column"));
        assertThat(admit(forwarder("transfers"), ASYNC, new ClientSession("rewind-bank", "public"), PUBLIC))
                .contains(new GatewayAnswer.Refused("42703", "E-SGC-86: no column"));
    }

    // [utest -> dsn~grant-snapshot-as-events~1]
    @Test
    void anAsynchronousWriteTheRoleMayNotMakeIsRefusedWhenItArrivesAndWhenItRuns() {
        this.grantRefusal = Optional.of(new GatewayAnswer.Refused("42501", "E-SGC-122: lacks INSERT"));
        assertThat(admit(forwarder("transfers"), ASYNC, new ClientSession("rewind-bank", "public"), PUBLIC))
                .contains(new GatewayAnswer.Refused("42501", "E-SGC-122: lacks INSERT"));
        assertThat(this.checked).contains("grants of teller on transfers");
        assertThat(runs(forwarder("transfers"), ASYNC, List.of(), NONE))
                .isEqualTo(new GatewayAnswer.Refused("42501", "E-SGC-122: lacks INSERT"));
        assertThat(this.appended).isEmpty();
    }

    // [utest -> dsn~synchronous-transaction-applied-alone~1]
    @Test
    void aWriteWithoutTheAsynchronousMarkerPassesThroughAlsoOnABufferedSchema() {
        assertThat(admit(forwarder("transfers"), "any", new ClientSession("rewind-bank", "public"), PUBLIC)).isEmpty();
        assertThat(this.counted).containsExactly("PASS_THROUGH transfers");
        assertThat(this.checked).isEmpty();
    }

    @Test
    void theFirstAsynchronousWriteOfASchemaRegistersItOnce() {
        admit(forwarder("reporting"), ASYNC, new ClientSession("rewind-bank", "public"), PUBLIC);
        admit(forwarder("reporting"), ASYNC, new ClientSession("rewind-bank", "public"), PUBLIC);
        assertThat(this.configurations.find(Set.of("reporting"))).containsEntry("reporting",
                new SchemaConfiguration("reporting", SchemaMode.BUFFERED, "rewind-bank"));
        assertThat(this.checked).containsOnlyOnce("registration of reporting on rewind-bank");
        assertThat(this.configurations.audit).containsOnlyOnce("gateway declared reporting");
    }

    @Test
    void aSchemaThatMayNotTakeAsynchronousWritesIsRefusedAndNotRegistered() {
        this.registrationRefusal = Optional.of(new GatewayAnswer.Refused("42501", "E-SGC-98: cannot"));
        assertThat(admit(forwarder("archive"), ASYNC, new ClientSession("rewind-bank", "public"), PUBLIC))
                .contains(new GatewayAnswer.Refused("42501", "E-SGC-98: cannot"));
        assertThat(this.configurations.find(Set.of("archive"))).isEmpty();
    }

    @Test
    void aLeadingSgcCommentThatIsNoMarkerIsRefusedBeforeItIsRouted() {
        assertThat(admit(forwarder("transfers"), "/* sgc: later */ any", new ClientSession("rewind-bank", "public"),
                PUBLIC).map(GatewayAnswer.Refused.class::cast)).hasValueSatisfying(refusal -> {
                    assertThat(refusal.sqlState()).isEqualTo("42601");
                    assertThat(refusal.message()).startsWith("E-SGC-99:");
                });
        assertThat(this.counted).isEmpty();
    }

    @Test
    void aWriteOfAPassThroughSchemaIsNotChecked() {
        this.checkRefusal = Optional.of(new GatewayAnswer.Refused("42703", "E-SGC-86: no column"));
        assertThat(admit(forwarder("accounts"), "any", new ClientSession("rewind-bank", "public"), PUBLIC)).isEmpty();
        assertThat(this.checked).isEmpty();
    }

    // [utest -> dsn~statement-nesting-limit-before-parsing~1]
    @Test
    void aStatementNestedTooDeeplyIsRefusedBeforeItIsRouted() {
        final StatementForwarderUseCase forwarder = new StatementForwarderUseCase(sql -> {
            throw new StatementTooComplexException(201, 200);
        }, this.configurations, (route, schemas) -> this.counted.add(route.name()), this.checks, this.grants,
                this.writes, (reference, login, table, privileges) -> Optional.of(true),
                (rule, reference) -> this.counted.add("refused " + rule), "reference", Duration.ofMillis(200), Duration.ofMillis(300),
                Duration.ofMillis(100));
        assertThat(admit(forwarder, "any", new ClientSession("rewind-bank", "public"), PUBLIC))
                .contains(new GatewayAnswer.Refused("54001", "E-SGC-89: deeper than 200"));
        assertThat(this.counted).isEmpty();
    }

    // [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
    @Test
    void aWriteIntoAnExclusiveSchemaIsRefusedByTheFirstRuleItBreaksAndTheRefusalIsCounted() {
        this.configurations.save(new SchemaConfiguration("bank", SchemaMode.EXCLUSIVE_REPLICABLE, "rewind-bank"), "dba");
        final RelationName transfers = RelationName.of("bank", "transfers");
        final List<Optional<WritePinning>> pins = new ArrayList<>(List.of(Optional.empty(),
                Optional.of(WritePinning.pinned("INSERT", List.of(), transfers, Set.of("INSERT")))));
        final List<Optional<Boolean>> answers = new ArrayList<>(List.of(Optional.of(false), Optional.of(true)));
        final StatementForwarderUseCase forwarder = new StatementForwarderUseCase(new StatementGrammar() {
            @Override
            public StatementAnalysis analyze(final String sql) {
                return new StatementAnalysis(StatementKind.WRITE, Set.of(transfers));
            }

            @Override
            public Optional<WritePinning> pin(final String sql) {
                return pins.size() > 1 ? pins.removeFirst() : pins.getFirst();
            }
        }, this.configurations, (route, schemas) -> { }, this.checks, this.grants, this.writes,
                (reference, login, table, privileges) -> answers.size() > 1 ? answers.removeFirst() : answers.getFirst(),
                (rule, reference) -> this.counted.add("refused " + rule), "reference", Duration.ofMillis(200), Duration.ofMillis(300),
                Duration.ofMillis(100));
        final ClientSession bank = new ClientSession("rewind-bank", "bank");
        final SessionSearchPath path = SessionSearchPath.of("bank");
        assertThat(admit(forwarder, "INSERT", bank, path)).hasValueSatisfying(answer -> assertThat(
                ((GatewayAnswer.Refused) answer).message()).startsWith("E-SGC-165:"));
        assertThat(admit(forwarder, "INSERT", bank, path)).hasValueSatisfying(answer -> assertThat(
                ((GatewayAnswer.Refused) answer).sqlState()).isEqualTo("42501"));
        assertThat(admit(forwarder, "INSERT", bank, path)).contains(new GatewayAnswer.Deferred());
        assertThat(this.counted).containsExactly("refused E-SGC-165", "refused E-SGC-166");
    }

    // [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
    @Test
    void anAsynchronousWriteIntoAnExclusiveSchemaGoesIntoItsLogWithItsDecidedSlotsAndADeadlineIsRefused() {
        this.configurations.save(new SchemaConfiguration("bank", SchemaMode.EXCLUSIVE_REPLICABLE, "rewind-bank"), "dba");
        final RelationName transfers = RelationName.of("bank", "transfers");
        final StatementForwarderUseCase forwarder = new StatementForwarderUseCase(new StatementGrammar() {
            @Override
            public StatementAnalysis analyze(final String sql) {
                return new StatementAnalysis(StatementKind.WRITE, Set.of(transfers));
            }

            @Override
            public Optional<WritePinning> pin(final String sql) {
                return Optional.of(WritePinning.pinned("INSERT INTO bank.transfers VALUES ($1, $2, $3)",
                        List.of(new WritePinning.Slot(2, net.skycomposer.sgc.database.spi.SlotKind.DRAWN_UUID,
                                "gen_random_uuid()"), new WritePinning.Slot(3,
                                        net.skycomposer.sgc.database.spi.SlotKind.ACCEPTANCE_TIME, "now()")),
                        transfers, Set.of("INSERT")));
            }
        }, this.configurations, (route, schemas) -> { }, this.checks, this.grants, this.writes,
                (reference, login, table, privileges) -> Optional.of(true),
                (rule, reference) -> this.counted.add("refused " + rule), "reference", Duration.ofMillis(200), Duration.ofMillis(300),
                Duration.ofMillis(100));
        final ClientSession bank = new ClientSession("rewind-bank", "bank");
        final SessionSearchPath path = SessionSearchPath.of("bank");
        final String async = "/* sgc: async */ INSERT INTO bank.transfers VALUES ($1, gen_random_uuid(), now())";

        assertThat(admit(forwarder, async, bank, path)).contains(new GatewayAnswer.Deferred());
        final GatewayAnswer answer = forwarder.buffer(ClientStatement.bound(async, List.of("10"), NONE), bank, TELLER,
                path, ClientTransaction.none()).answer().orElseThrow();

        assertThat(answer).isInstanceOf(GatewayAnswer.Accepted.class);
        assertThat(this.appended).singleElement().satisfies(logged -> {
            final AsynchronousWrites.Write write = logged.writes().getFirst();
            assertThat(write.sql()).isEqualTo("INSERT INTO bank.transfers VALUES ($1, $2, $3)");
            assertThat(write.parameters().getFirst()).isEqualTo("10");
            assertThat(java.util.UUID.fromString(write.parameters().get(1)).version()).isEqualTo(4);
            assertThat(write.parameters().get(2)).isNull();
            assertThat(write.decided()).containsOnlyKeys(1, 2);
        });
        final String deadline = "/* sgc: async deadline='2 min' */ INSERT INTO bank.transfers VALUES ($1, now())";
        assertThat(forwarder.buffer(ClientStatement.bound(deadline, List.of("11"), NONE), bank, TELLER, path,
                ClientTransaction.none()).answer()).containsInstanceOf(GatewayAnswer.Accepted.class);
        assertThat(this.appended).last().satisfies(logged -> {
            assertThat(logged.deadline()).contains(Duration.ofMinutes(2));
            assertThat(logged.answered()).isFalse();
        });
        assertThat(this.awaitedOutcomes).isEmpty();
    }

    private Optional<Boolean> mayChangeStructure = Optional.of(true);

    private StatementForwarderUseCase exclusiveForwarder() {
        this.configurations.save(new SchemaConfiguration("bank", SchemaMode.EXCLUSIVE_REPLICABLE, "rewind-bank"), "dba");
        final RelationName transfers = RelationName.of("bank", "transfers");
        return new StatementForwarderUseCase(new StatementGrammar() {
            @Override
            public StatementAnalysis analyze(final String sql) {
                return new StatementAnalysis(sql.startsWith("CREATE") ? StatementKind.DDL : StatementKind.WRITE,
                        Set.of(transfers));
            }

            @Override
            public Optional<WritePinning> pin(final String sql) {
                return Optional.of(WritePinning.pinned("INSERT INTO bank.transfers VALUES ($1)", List.of(), transfers,
                        Set.of("INSERT")));
            }
        }, this.configurations, (route, schemas) -> { }, this.checks, this.grants, this.writes, new GatewayWriters() {
            @Override
            public Optional<Boolean> mayWrite(final String reference, final String login, final RelationName table,
                    final Set<String> privileges) {
                return Optional.of(true);
            }

            @Override
            public Optional<Boolean> mayChangeStructure(final String reference, final String login,
                    final String schema) {
                return StatementForwarderUseCaseTest.this.mayChangeStructure;
            }
        }, (rule, reference) -> this.counted.add("refused " + rule), "reference", Duration.ofMillis(200),
                Duration.ofSeconds(30), Duration.ofSeconds(1));
    }

    private static final ClientSession BANK = new ClientSession("rewind-bank", "bank");

    /** Sends a statement into schema bank of the session's transaction, and keeps the transaction afterwards. */
    private Optional<GatewayAnswer> arrivesInBank(final StatementForwarderUseCase forwarder, final String sql,
            final ClientStatement.Transaction status) {
        final StatementForwarderUseCase.Decided decided = forwarder.admit(ClientStatement.unbound(sql, status), BANK,
                TELLER, SessionSearchPath.of("bank"), this.transaction);
        this.transaction = decided.transaction();
        return decided.answer();
    }

    /** Runs a deferred statement into schema bank of the session's transaction, and keeps the transaction. */
    private GatewayAnswer runsInBank(final StatementForwarderUseCase forwarder, final String sql,
            final ClientStatement.Transaction status) {
        final StatementForwarderUseCase.Decided decided = forwarder.buffer(ClientStatement.bound(sql, List.of(),
                status), BANK, TELLER, SessionSearchPath.of("bank"), this.transaction);
        this.transaction = decided.transaction();
        return decided.answer().orElseThrow();
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aSynchronousTransactionBlockIsLoggedAtCommitAndAnsweredFromItsOutcome() {
        final StatementForwarderUseCase forwarder = exclusiveForwarder();
        this.outcome = Optional.of(new AsynchronousWrites.Outcome(List.of(1L, 1L), Optional.empty()));

        for (final String insert : List.of("INSERT INTO bank.transfers VALUES (1)",
                "INSERT INTO bank.transfers VALUES (2)")) {
            assertThat(arrivesInBank(forwarder, insert, OPEN)).contains(new GatewayAnswer.Deferred());
            assertThat(runsInBank(forwarder, insert, OPEN)).isInstanceOf(GatewayAnswer.Accepted.class);
        }
        assertThat(this.appended).isEmpty();
        assertThat(this.transaction.chosen()).contains(WriteMode.SYNCHRONOUS);
        assertThat(arrivesInBank(forwarder, "COMMIT", OPEN)).contains(new GatewayAnswer.Deferred());

        assertThat(runsInBank(forwarder, "COMMIT", OPEN)).isEqualTo(new GatewayAnswer.EndsTransaction("COMMIT",
                new GatewayAnswer.Completed("COMMIT", "")));
        assertThat(this.appended).singleElement().satisfies(logged -> {
            assertThat(logged.writes()).hasSize(2);
            assertThat(logged.answered()).isTrue();
            assertThat(logged.deadline()).contains(Duration.ofSeconds(30));
        });
        assertThat(this.awaitedOutcomes).containsExactly("bank@1 for PT31S");
        assertThat(this.transaction.held()).isEmpty();
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aSynchronousTransactionBlockTheReferenceDiscardedIsRolledBackWithItsSqlState() {
        final StatementForwarderUseCase forwarder = exclusiveForwarder();
        this.outcome = Optional.of(new AsynchronousWrites.Outcome(List.of(), Optional.of("23505")));
        arrivesInBank(forwarder, "INSERT INTO bank.transfers VALUES (1)", OPEN);
        runsInBank(forwarder, "INSERT INTO bank.transfers VALUES (1)", OPEN);
        arrivesInBank(forwarder, "COMMIT", OPEN);

        assertThat(runsInBank(forwarder, "COMMIT", OPEN)).isInstanceOfSatisfying(GatewayAnswer.EndsTransaction.class,
                ends -> {
                    assertThat(ends.statement()).isEqualTo("ROLLBACK");
                    assertThat(((GatewayAnswer.Refused) ends.answer()).sqlState()).isEqualTo("23505");
                });
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aStructureChangeIsLoggedUnchangedAndAnsweredWithItsCommandTag() {
        final StatementForwarderUseCase forwarder = exclusiveForwarder();
        this.outcome = Optional.of(new AsynchronousWrites.Outcome(List.of(0L), Optional.empty()));
        final String create = "CREATE TABLE bank.fees (id INT PRIMARY KEY)";

        assertThat(arrivesInBank(forwarder, create, NONE)).contains(new GatewayAnswer.Deferred());
        assertThat(runsInBank(forwarder, create, NONE)).isEqualTo(new GatewayAnswer.Completed("CREATE TABLE", ""));
        assertThat(this.appended).singleElement().satisfies(logged -> {
            assertThat(logged.writes()).containsExactly(new AsynchronousWrites.Write(create, List.of(),
                    new java.util.TreeMap<>()));
            assertThat(logged.answered()).isTrue();
        });
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aStructureChangeByALoginOutsideTheOwnerRoleIsRefused() {
        final StatementForwarderUseCase forwarder = exclusiveForwarder();
        this.mayChangeStructure = Optional.of(false);

        assertThat(arrivesInBank(forwarder, "CREATE TABLE bank.fees (id INT)", NONE)).hasValueSatisfying(answer ->
                assertThat(answer).isInstanceOfSatisfying(GatewayAnswer.Refused.class, refused -> {
                    assertThat(refused.sqlState()).isEqualTo("42501");
                    assertThat(refused.message()).startsWith("E-SGC-172:").contains("teller", "bank");
                }));
        this.mayChangeStructure = Optional.empty();
        assertThat(arrivesInBank(forwarder, "CREATE TABLE bank.fees (id INT)", NONE)).hasValueSatisfying(answer ->
                assertThat(((GatewayAnswer.Refused) answer).message()).startsWith("E-SGC-173:"));
        assertThat(this.counted).contains("refused E-SGC-172", "refused E-SGC-173");
        assertThat(this.appended).isEmpty();
    }

    @Test
    void answersTheCommandTagOfAStructureChange() {
        assertThat(StatementForwarderUseCase.structureTag("create table t (a int)")).isEqualTo("CREATE TABLE");
        assertThat(StatementForwarderUseCase.structureTag("/* sgc: sync */ CREATE UNIQUE INDEX i ON t (a)"))
                .isEqualTo("CREATE INDEX");
        assertThat(StatementForwarderUseCase.structureTag("CREATE OR REPLACE VIEW v AS SELECT 1"))
                .isEqualTo("CREATE VIEW");
        assertThat(StatementForwarderUseCase.structureTag("DROP MATERIALIZED VIEW v")).isEqualTo("DROP MATERIALIZED VIEW");
        assertThat(StatementForwarderUseCase.structureTag("-- x\nALTER TABLE t ADD b int")).isEqualTo("ALTER TABLE");
        assertThat(StatementForwarderUseCase.structureTag("CREATE")).isEqualTo("CREATE");
        assertThat(StatementForwarderUseCase.structureTag("TRUNCATE t")).isEqualTo("TRUNCATE");
        assertThat(StatementForwarderUseCase.structureTag("  ")).isEmpty();
    }

    private GatewayAnswer writesSynchronously(final StatementForwarderUseCase forwarder, final String sql) {
        final ClientSession bank = new ClientSession("rewind-bank", "bank");
        assertThat(admit(forwarder, sql, bank, SessionSearchPath.of("bank"))).contains(new GatewayAnswer.Deferred());
        return forwarder.buffer(ClientStatement.bound(sql, List.of("10"), NONE), bank, TELLER,
                SessionSearchPath.of("bank"), ClientTransaction.none()).answer().orElseThrow();
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aSynchronousWriteIntoAnExclusiveSchemaIsAnsweredFromTheOutcomeTheReferenceRecorded() {
        final StatementForwarderUseCase forwarder = exclusiveForwarder();
        this.outcome = Optional.of(new AsynchronousWrites.Outcome(List.of(1L), Optional.empty()));

        assertThat(writesSynchronously(forwarder, "INSERT INTO bank.transfers VALUES ($1)"))
                .isEqualTo(new GatewayAnswer.Completed("INSERT 0 1", ""));
        assertThat(this.appended).singleElement().satisfies(logged -> {
            assertThat(logged.answered()).isTrue();
            assertThat(logged.deadline()).contains(Duration.ofSeconds(30));
        });
        assertThat(this.awaitedOutcomes).containsExactly("bank@1 for PT31S");
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aSynchronousWriteTheReferenceDiscardedIsRefusedWithItsSqlStateAndNoValue() {
        final StatementForwarderUseCase forwarder = exclusiveForwarder();
        this.outcome = Optional.of(new AsynchronousWrites.Outcome(List.of(), Optional.of("23505")));

        assertThat(writesSynchronously(forwarder, "/* sgc: sync */ INSERT INTO bank.transfers VALUES ($1)"))
                .isInstanceOfSatisfying(GatewayAnswer.Refused.class, refused -> {
                    assertThat(refused.sqlState()).isEqualTo("23505");
                    assertThat(refused.message()).startsWith("E-SGC-170:").contains("tx-1").doesNotContain("10");
                });
        assertThat(this.awaitedOutcomes).containsExactly("bank@1 for PT31S");
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void aSynchronousWriteWithoutAnOutcomeInTimeIsRefusedRetryablyNamingItsTransaction() {
        final StatementForwarderUseCase forwarder = exclusiveForwarder();

        assertThat(writesSynchronously(forwarder, "INSERT INTO bank.transfers VALUES ($1)"))
                .isInstanceOfSatisfying(GatewayAnswer.Refused.class, refused -> {
                    assertThat(refused.sqlState()).isEqualTo("40003");
                    assertThat(refused.message()).startsWith("E-SGC-169:").contains("tx-1");
                });
    }

    @Test
    void aSynchronousWriteThatIsNotInTheLogIsAnsweredWithTheLogsRefusal() {
        final StatementForwarderUseCase forwarder = exclusiveForwarder();
        this.logAnswer = new GatewayAnswer.Refused("53400", "E-SGC-99: full");

        assertThat(writesSynchronously(forwarder, "INSERT INTO bank.transfers VALUES ($1)"))
                .isEqualTo(new GatewayAnswer.Refused("53400", "E-SGC-99: full"));
        assertThat(this.awaitedOutcomes).isEmpty();
    }

    @Test
    void aSynchronousWriteIntoAnExclusiveSchemaInsideATransactionBlockIsHeldUntilCommit() {
        final StatementForwarderUseCase forwarder = exclusiveForwarder();
        assertThat(arrivesInBank(forwarder, "INSERT INTO bank.transfers VALUES (1)", OPEN))
                .contains(new GatewayAnswer.Deferred());
        runsInBank(forwarder, "INSERT INTO bank.transfers VALUES (1)", OPEN);
        assertThat(this.transaction.held()).hasValueSatisfying(held -> assertThat(held.writes()).hasSize(1));
        assertThat(this.appended).isEmpty();
    }

    @Test
    void aSynchronousTimeoutAboveTenMinutesIsRefusedAtStart() {
        assertThatThrownBy(() -> new StatementForwarderUseCase(sql -> null, this.configurations, (route, schemas) -> { },
                this.checks, this.grants, this.writes, (reference, login, table, privileges) -> Optional.of(true),
                (rule, reference) -> { }, "reference", Duration.ofMillis(200), Duration.ofMinutes(11),
                Duration.ofSeconds(1))).hasMessageStartingWith("E-SGC-171:");
    }

    @Test
    void answersTheCommandTagOfAWriteWithTheRowsItChanged() {
        assertThat(StatementForwarderUseCase.completedTag("/* sgc: sync */ update t set a = 1", 3)).isEqualTo("UPDATE 3");
        assertThat(StatementForwarderUseCase.completedTag("INSERT INTO t VALUES (1)", 1)).isEqualTo("INSERT 0 1");
    }

    @Test
    void aStructureChangeForgetsTheCachedStructuresOfItsSchemas() {
        assertThat(admit(forwarder(StatementKind.DDL, "accounts"), "any", new ClientSession("rewind-bank", "public"),
                PUBLIC)).isEmpty();
        assertThat(this.checked).containsExactly("forgot [accounts] on rewind-bank");
    }

    @Test
    void aStatementOnAnotherReferenceThanTheSessionsIsRefused() {
        assertThat(admit(forwarder("accounts"), "any", new ClientSession("reference", "public"), PUBLIC)
                .map(GatewayAnswer.Refused.class::cast)).hasValueSatisfying(refusal -> assertThat(refusal.message()).startsWith("E-SGC-28:")
                        .contains("connected to 'reference'"));
    }

    private StatementForwarderUseCase.Awaiting awaitsAfter(final StatementForwarderUseCase forwarder, final String sql,
            final ClientStatement.Transaction status, final OwnAsynchronousWrites own) {
        final StatementForwarderUseCase.Decided decided = forwarder.admit(ClientStatement.unbound(sql, status), SESSION,
                TELLER, PUBLIC, this.transaction);
        final StatementForwarderUseCase.Awaiting awaiting = forwarder.awaitOwnWrites(decided, own);
        this.transaction = awaiting.decided().transaction();
        return awaiting;
    }

    private OwnAsynchronousWrites writtenAsynchronously() {
        final StatementForwarderUseCase forwarder = forwarder("transfers");
        final StatementForwarderUseCase.Decided decided = forwarder.buffer(ClientStatement.bound(ASYNC, List.of(), NONE),
                SESSION, TELLER, PUBLIC, this.transaction);
        final StatementForwarderUseCase.Awaiting awaiting = forwarder.awaitOwnWrites(decided,
                OwnAsynchronousWrites.none());
        assertThat(this.awaitedApplies).as("a write the gateway answers waits for nothing").isEmpty();
        return awaiting.own();
    }

    // [utest -> dsn~synchronous-transaction-applied-alone~1]
    @Test
    void aReadWaitsForTheSessionsOwnAsynchronousWritesIntoTheSchemasItNamesOnly() {
        final OwnAsynchronousWrites own = writtenAsynchronously();
        assertThat(own.awaitedBy("rewind-bank", List.of("transfers"))).hasSize(1);
        final StatementForwarderUseCase.Awaiting other = awaitsAfter(forwarder(StatementKind.READ, "accounts"), "any",
                NONE, own);
        assertThat(this.awaitedApplies).isEmpty();
        assertThat(other.own()).isEqualTo(own);
        final StatementForwarderUseCase.Awaiting read = awaitsAfter(forwarder(StatementKind.READ, "transfers"),
                "SELECT 1", NONE, own);
        assertThat(this.awaitedApplies).containsExactly("transfers@1");
        assertThat(read.decided().answer()).isEmpty();
        assertThat(read.warning()).isEmpty();
        assertThat(read.own()).isEqualTo(OwnAsynchronousWrites.none());
    }

    @Test
    void aReadThatWaitedTooLongRunsWithAWarningAndKeepsWaitingNextTime() {
        final OwnAsynchronousWrites own = writtenAsynchronously();
        this.appliedInTime = false;
        final StatementForwarderUseCase.Awaiting read = awaitsAfter(forwarder(StatementKind.READ, "transfers"),
                "SELECT 1", NONE, own);
        assertThat(read.decided().answer()).isEmpty();
        assertThat(read.warning()).hasValueSatisfying(warning -> assertThat(warning).startsWith("W-SGC-120:")
                .contains("transfers"));
        assertThat(read.own()).isEqualTo(own);
    }

    @Test
    void aSynchronousStatementThatWaitedTooLongIsRefusedAndFailsItsTransaction() {
        final OwnAsynchronousWrites own = writtenAsynchronously();
        this.appliedInTime = false;
        final StatementForwarderUseCase.Awaiting write = awaitsAfter(forwarder(StatementKind.WRITE, "transfers"),
                "/* sgc: sync */ UPDATE 1", OPEN, own);
        assertThat(write.decided().answer()).hasValueSatisfying(answer -> assertThat(answer)
                .isInstanceOfSatisfying(GatewayAnswer.Refused.class, refusal -> {
                    assertThat(refusal.sqlState()).isEqualTo("55000");
                    assertThat(refusal.message()).startsWith("E-SGC-121:").contains("transfers");
                }));
        assertThat(write.warning()).isEmpty();
        assertThat(write.own()).isEqualTo(own);
        assertThat(this.transaction.failed()).isTrue();
    }

    @Test
    void theCommitOfHeldAsynchronousWritesIsWhatTheSessionWaitsFor() {
        final StatementForwarderUseCase forwarder = forwarder("transfers");
        arrives(forwarder, ASYNC, OPEN);
        runs(forwarder, ASYNC, List.of(), OPEN);
        final StatementForwarderUseCase.Decided committed = forwarder.buffer(
                ClientStatement.bound("COMMIT", List.of(), OPEN), SESSION, TELLER, PUBLIC, this.transaction);
        assertThat(forwarder.awaitOwnWrites(committed, OwnAsynchronousWrites.none()).own()
                .awaitedBy("rewind-bank", List.of("transfers")))
                .containsExactly(new OwnAsynchronousWrites.Awaited(
                        new OwnAsynchronousWrites.Awaited.Log("rewind-bank", "transfers"), 1));
    }

    @Test
    void aRefusedAsynchronousWriteIsNotWaitedFor() {
        this.logAnswer = new GatewayAnswer.Refused("58000", "E-SGC-105: lost");
        assertThat(writtenAsynchronously()).isEqualTo(OwnAsynchronousWrites.none());
    }
}
