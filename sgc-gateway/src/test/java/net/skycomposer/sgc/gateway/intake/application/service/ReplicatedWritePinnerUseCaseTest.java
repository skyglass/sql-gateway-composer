package net.skycomposer.sgc.gateway.intake.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.ClientSessionFacts;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.database.spi.SlotKind;
import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.database.spi.StatementKind;
import net.skycomposer.sgc.database.spi.StatementTooComplexException;
import net.skycomposer.sgc.database.spi.WritePinning;
import net.skycomposer.sgc.gateway.IntakeChecks;
import net.skycomposer.sgc.gateway.intake.application.port.StatementGrammar;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;

// [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
class ReplicatedWritePinnerUseCaseTest {
    private static final ClientSession SESSION = new ClientSession("rewind-bank", "bank");
    private static final RelationName TRANSFERS = RelationName.of("bank", "transfers");
    private final InMemorySchemaConfigurations configurations = new InMemorySchemaConfigurations(
            new SchemaConfiguration("bank", SchemaMode.EXCLUSIVE_REPLICABLE, "rewind-bank"),
            new SchemaConfiguration("ledger", SchemaMode.REPLICABLE, "rewind-bank"));
    private final IntakeChecks checks = mock(IntakeChecks.class);
    private final ClientSessionAccess access = mock(ClientSessionAccess.class);
    private final List<String> refused = new ArrayList<>();
    private Optional<Boolean> mayWrite = Optional.of(true);
    private StatementAnalysis analysis = new StatementAnalysis(StatementKind.WRITE, Set.of(TRANSFERS));
    private Optional<WritePinning> pinning = Optional.of(WritePinning.pinned("INSERT INTO bank.transfers VALUES ($1, $2)",
            List.of(new WritePinning.Slot(1, SlotKind.ACCEPTANCE_TIME, "now()"),
                    new WritePinning.Slot(2, SlotKind.SESSION_LOGIN, "current_user")),
            TRANSFERS, Set.of("INSERT")));
    private final StatementGrammar grammar = new StatementGrammar() {
        @Override
        public StatementAnalysis analyze(final String sql) {
            if (sql.startsWith("deep")) {
                throw new StatementTooComplexException(201, 200);
            }
            return ReplicatedWritePinnerUseCaseTest.this.analysis;
        }

        @Override
        public Optional<WritePinning> pin(final String sql) {
            return ReplicatedWritePinnerUseCaseTest.this.pinning;
        }
    };
    private final net.skycomposer.sgc.gateway.AsynchronousWrites writes = mock(
            net.skycomposer.sgc.gateway.AsynchronousWrites.class);
    private final ReplicatedWritePinnerUseCase pinner = new ReplicatedWritePinnerUseCase(this.grammar,
            this.configurations, (reference, login, table, privileges) -> this.mayWrite,
            (rule, reference) -> this.refused.add(rule + " on " + reference), this.checks, "rewind-bank",
            this.writes);

    ReplicatedWritePinnerUseCaseTest() {
        when(this.access.login()).thenReturn(Optional.of("teller"));
        when(this.access.settings()).thenReturn(SessionSettings.of(Map.of("TimeZone", "UTC", "DateStyle", "ISO, MDY")));
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void admitsARetrysWritesAsTheAdministratorsOwnAndAppendsThemUnderItsKey() {
        final org.mockito.ArgumentCaptor<net.skycomposer.sgc.gateway.AsynchronousWrites.AsynchronousTransaction> sent =
                org.mockito.ArgumentCaptor.forClass(net.skycomposer.sgc.gateway.AsynchronousWrites.AsynchronousTransaction.class);
        final net.skycomposer.sgc.gateway.AsynchronousWrites.Appended appended =
                new net.skycomposer.sgc.gateway.AsynchronousWrites.Appended(new GatewayAnswer.Accepted("INSERT 0 0", ""),
                        Optional.of("tx-9"), 9);
        when(this.writes.append(sent.capture())).thenReturn(appended);
        final List<net.skycomposer.sgc.database.spi.LogApplier.Write> retried = List.of(
                new net.skycomposer.sgc.database.spi.LogApplier.Write("INSERT INTO bank.transfers VALUES ($1)",
                        List.of("7")));

        assertThat(this.pinner.retryWrites(SESSION, this.access).append("bank", "\"bank\", public", retried,
                "sgc-retry:tx-4")).isEqualTo(appended);

        assertThat(sent.getValue().idempotencyKey()).contains("sgc-retry:tx-4");
        assertThat(sent.getValue().role()).isEqualTo("teller");
        assertThat(sent.getValue().searchPath().schemas()).containsExactly("bank", "public");
        assertThat(sent.getValue().writes()).extracting(net.skycomposer.sgc.gateway.AsynchronousWrites.Write::sql)
                .containsExactly("INSERT INTO bank.transfers VALUES ($1)");

        this.mayWrite = Optional.of(false);
        assertThat(this.pinner.retryWrites(SESSION, this.access).append("bank", "bank", retried, "sgc-retry:tx-4")
                .answer()).isInstanceOfSatisfying(GatewayAnswer.Refused.class,
                        refusal -> assertThat(refusal.sqlState()).isEqualTo("42501"));
        when(this.checks.tooComplex(any())).thenReturn(new GatewayAnswer.Refused("54001", "too complex"));
        assertThat(this.pinner.retryWrites(SESSION, this.access).append("bank", "bank", List.of(
                new net.skycomposer.sgc.database.spi.LogApplier.Write("deep", List.of())), "k").answer())
                .isEqualTo(new GatewayAnswer.Refused("54001", "too complex"));
        assertThat(ReplicatedWritePinnerUseCase.searchPath("\"a\"\"b\", c")).containsExactly("a\"b", "c");
    }

    @Test
    void previewsTheRewriteThePinnedValuesAndTheSessionsSettingsOfAnExclusiveWrite() {
        assertThat(this.pinner.preview("INSERT INTO bank.transfers VALUES (now(), current_user)", SESSION, this.access))
                .isEqualTo(rows("REPLICATE", null, "INSERT INTO bank.transfers VALUES ($1, $2)",
                        "$1 now(), $2 current_user = teller", "DateStyle=ISO, MDY; TimeZone=UTC"));
        assertThat(this.refused).isEmpty();
    }

    @Test
    void aPreviewIsRefusedAndCountedWhenTheWriteItselfWouldBe() {
        this.mayWrite = Optional.of(false);
        when(this.access.login()).thenReturn(Optional.empty());
        when(this.access.facts(any())).thenReturn(new ClientSessionFacts("auditor", false, Set.of()));
        assertThat(this.pinner.preview("INSERT INTO bank.transfers VALUES (now())", SESSION, this.access))
                .isInstanceOfSatisfying(GatewayAnswer.Refused.class, refusal -> {
                    assertThat(refusal.sqlState()).isEqualTo("42501");
                    assertThat(refusal.message()).startsWith("E-SGC-166:").contains("auditor");
                });
        assertThat(this.refused).containsExactly("E-SGC-166 on rewind-bank");
    }

    @Test
    void previewsTheRouteAndRefusalOfAWriteOutsideAnExclusiveSchemaWithoutRewritingIt() {
        when(this.access.settings()).thenReturn(SessionSettings.none());
        this.analysis = new StatementAnalysis(StatementKind.WRITE, Set.of(RelationName.of("ledger", "entries")));
        final GatewayAnswer answer = this.pinner.preview("INSERT INTO ledger.entries VALUES (1)", SESSION, this.access);
        assertThat(answer).isInstanceOfSatisfying(GatewayAnswer.Rows.class, rows -> {
            assertThat(rows.rows().getFirst().getFirst()).isEqualTo("REPLICATE");
            assertThat(rows.rows().getFirst().get(1)).startsWith("E-SGC-20:");
            assertThat(rows.rows().getFirst().subList(2, 5)).containsExactly("INSERT INTO ledger.entries VALUES (1)",
                    null, null);
        });
        this.analysis = new StatementAnalysis(StatementKind.READ, Set.of(TRANSFERS));
        assertThat(((GatewayAnswer.Rows) this.pinner.preview("SELECT 1", SESSION, this.access)).rows().getFirst()
                .getFirst()).isEqualTo("PASS_THROUGH");
    }

    @Test
    void aGrammarThatCannotPinPinsNothing() {
        final StatementGrammar plain = sql -> this.analysis;
        assertThat(plain.pin("INSERT INTO bank.transfers VALUES (now())")).isEmpty();
    }

    @Test
    void aPreviewNestedTooDeeplyIsRefusedByTheIntakeCheck() {
        final GatewayAnswer.Refused tooDeep = new GatewayAnswer.Refused("54001", "E-SGC-89: deeper than 200");
        when(this.checks.tooComplex(any())).thenReturn(tooDeep);
        assertThat(this.pinner.preview("deep", SESSION, this.access)).isEqualTo(tooDeep);
    }

    private static GatewayAnswer.Rows rows(final String... values) {
        return new GatewayAnswer.Rows(ReplicatedWritePinnerUseCase.PREVIEW_COLUMNS,
                List.of(java.util.Arrays.asList(values)), "SELECT 1");
    }
}
