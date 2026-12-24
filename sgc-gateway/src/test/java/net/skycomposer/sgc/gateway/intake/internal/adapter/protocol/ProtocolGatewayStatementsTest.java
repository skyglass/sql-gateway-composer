package net.skycomposer.sgc.gateway.intake.internal.adapter.protocol;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.ClientSessionFacts;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.gateway.AsynchronousOutcomes;
import net.skycomposer.sgc.gateway.intake.application.port.GatewayStatementParser;
import net.skycomposer.sgc.gateway.intake.application.service.SchemaDeclarerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.LongReadRunnerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.SchemaListerUseCase;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.GatewayStatement;
import net.skycomposer.sgc.gateway.intake.domain.ListedSchema;
import net.skycomposer.sgc.gateway.intake.domain.Refusal;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaListing;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;

class ProtocolGatewayStatementsTest {
    private static final ClientSession SESSION = new ClientSession("rewind-bank", "public");
    private static final GatewayStatement.Removed CREATE = new GatewayStatement.Removed("CREATE GATEWAY SCHEMA");
    private static final Instant AT = Instant.parse("2026-12-09T10:00:00Z");

    private final GatewayStatementParser parser = mock(GatewayStatementParser.class);
    private final SchemaDeclarerUseCase declarer = mock(SchemaDeclarerUseCase.class);
    private final SchemaListerUseCase lister = mock(SchemaListerUseCase.class);
    private final ClientSessionAccess access = mock(ClientSessionAccess.class);
    private final AsynchronousOutcomes outcomes = mock(AsynchronousOutcomes.class);
    private final LongReadRunnerUseCase longReads = mock(LongReadRunnerUseCase.class);
    private final net.skycomposer.sgc.gateway.intake.application.service.ExclusiveSchemaDeclarerUseCase exclusive = mock(
            net.skycomposer.sgc.gateway.intake.application.service.ExclusiveSchemaDeclarerUseCase.class);
    private final net.skycomposer.sgc.gateway.intake.application.service.ReplicatedWritePinnerUseCase pinner = mock(
            net.skycomposer.sgc.gateway.intake.application.service.ReplicatedWritePinnerUseCase.class);
    private final ProtocolGatewayStatements statements = new ProtocolGatewayStatements(this.parser, this.declarer,
            this.lister, this.outcomes, this.longReads, this.exclusive, this.pinner);

    // [utest -> dsn~antlr-grammar-for-extension-statements~1]
    @Test
    void retriesADeadLetterAsTheSessionsLoginAndRefusesItWithoutARetrier() {
        when(this.parser.mayBeGatewayStatement(any())).thenReturn(true);
        when(this.parser.parse("retry")).thenReturn(Optional.of(new GatewayStatement.RetryDeadLetter("t-1")));
        when(this.access.login()).thenReturn(Optional.of("admin"));
        final java.util.List<String> retried = new java.util.ArrayList<>();
        final ProtocolGatewayStatements retrying = new ProtocolGatewayStatements(this.parser, this.declarer,
                this.lister, this.outcomes, this.longReads, this.exclusive, this.pinner,
                (reference, id, login, writes) -> {
                    retried.add(reference + " " + id + " " + login);
                    return new GatewayAnswer.Completed("RETRY GATEWAY DEAD LETTER");
                });

        assertThat(this.statements.describe("retry")).contains(java.util.List.of());
        assertThat(retrying.answer("retry", SESSION, this.access))
                .contains(new GatewayAnswer.Completed("RETRY GATEWAY DEAD LETTER"));
        assertThat(retried).containsExactly("rewind-bank t-1 admin");
        assertThat(this.statements.answer("retry", SESSION, this.access)).hasValueSatisfying(answer ->
                assertThat(answer).isInstanceOf(GatewayAnswer.Refused.class));
    }

    // [utest -> dsn~antlr-grammar-for-extension-statements~1]
    @Test
    void describesTheListWithItsColumnsARemovedStatementWithoutAndAnyOtherStatementNot() {
        when(this.parser.mayBeGatewayStatement(any())).thenReturn(true);
        when(this.parser.parse("list")).thenReturn(Optional.of(new GatewayStatement.ListDeclarations()));
        when(this.parser.parse("create")).thenReturn(Optional.of(CREATE));
        assertThat(this.statements.describe("list")).contains(ProtocolGatewayStatements.COLUMNS);
        assertThat(this.statements.describe("create")).contains(List.of());
        assertThat(this.statements.describe("CREATE GATEWAY nonsense")).isEmpty();
        when(this.parser.mayBeGatewayStatement("SELECT 1")).thenReturn(false);
        assertThat(this.statements.describe("SELECT 1")).isEmpty();
    }

    // [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
    @Test
    void describesAndAnswersAPreviewWithThePinner() {
        when(this.parser.mayBeGatewayStatement(any())).thenReturn(true);
        when(this.parser.parse("preview")).thenReturn(Optional.of(new GatewayStatement.Preview("DELETE FROM bank.t")));
        final GatewayAnswer rows = new GatewayAnswer.Rows(
                net.skycomposer.sgc.gateway.intake.application.service.ReplicatedWritePinnerUseCase.PREVIEW_COLUMNS,
                List.of(), "SELECT 1");
        when(this.pinner.preview("DELETE FROM bank.t", SESSION, this.access)).thenReturn(rows);
        assertThat(this.statements.describe("preview")).contains(
                net.skycomposer.sgc.gateway.intake.application.service.ReplicatedWritePinnerUseCase.PREVIEW_COLUMNS);
        assertThat(this.statements.answer("preview", SESSION, this.access)).contains(rows);
    }

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    void describesAndAnswersTheOutcomeOfATransactionWithTheWriteIntakesOutcomes() {
        final GatewayStatement.ShowOutcome show = new GatewayStatement.ShowOutcome("pay-1", Optional.of("1 s"));
        when(this.parser.mayBeGatewayStatement(any())).thenReturn(true);
        when(this.parser.parse("outcome")).thenReturn(Optional.of(show));
        final GatewayAnswer rows = new GatewayAnswer.Rows(AsynchronousOutcomes.COLUMNS, List.of(), "SHOW");
        when(this.outcomes.outcome("rewind-bank", "pay-1", Optional.of("1 s"), this.access)).thenReturn(rows);
        assertThat(this.statements.describe("outcome")).contains(AsynchronousOutcomes.COLUMNS);
        assertThat(this.statements.answer("outcome", SESSION, this.access)).contains(rows);
    }

    // [utest -> dsn~schemas-declared-only-with-sql~1]
    @Test
    void answersTheListWithOneRowPerListedSchemaAndNoDeclarerOfAnother() {
        when(this.parser.parse("list")).thenReturn(Optional.of(new GatewayStatement.ListDeclarations()));
        when(this.lister.list(eq(SESSION), any())).thenReturn(new SchemaListing.Listed(List.of(
                new ListedSchema(new SchemaConfiguration("accounts", SchemaMode.BUFFERED, "rewind-bank"),
                        Optional.of("teller"), AT),
                new ListedSchema(new SchemaConfiguration("ledger", SchemaMode.REPLICABLE, "rewind-bank"),
                        Optional.empty(), AT),
                new ListedSchema(new SchemaConfiguration("bank", SchemaMode.EXCLUSIVE_REPLICABLE, "rewind-bank"),
                        Optional.of("teller"), AT, new java.util.LinkedHashMap<>(java.util.Map.of("rewind-bank",
                                net.skycomposer.sgc.gateway.intake.domain.DatabaseState.READY))))));
        assertThat(this.statements.answer("list", SESSION, this.access)).contains(new GatewayAnswer.Rows(
                ProtocolGatewayStatements.COLUMNS,
                List.of(Arrays.asList("accounts", "BUFFERED", "rewind-bank", "teller", "2026-12-09T10:00:00Z", null),
                        Arrays.asList("ledger", "REPLICABLE", "rewind-bank", null, "2026-12-09T10:00:00Z", null),
                        List.of("bank", "EXCLUSIVE_REPLICABLE", "rewind-bank", "teller", "2026-12-09T10:00:00Z",
                                "rewind-bank: ready")),
                "SHOW"));
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void answersADeclarationWithItsWarningsOrItsRefusalAndAnEndedDeclaration() {
        final GatewayStatement.DeclareExclusive declare = new GatewayStatement.DeclareExclusive("bank",
                List.of("rewind-bank"), Optional.empty());
        final GatewayStatement.EndExclusive end = new GatewayStatement.EndExclusive("bank");
        when(this.parser.mayBeGatewayStatement(any())).thenReturn(true);
        when(this.parser.parse("declare")).thenReturn(Optional.of(declare));
        when(this.parser.parse("end")).thenReturn(Optional.of(end));
        when(this.exclusive.declare(eq(declare), eq(SESSION), any())).thenReturn(
                new net.skycomposer.sgc.gateway.intake.domain.ExclusiveDeclaration.Declared("bank", java.util.Map.of(
                        "rewind-bank", net.skycomposer.sgc.gateway.intake.domain.DatabaseState.READY),
                        List.of("W-SGC-163: one", "W-SGC-163: two")),
                new net.skycomposer.sgc.gateway.intake.domain.ExclusiveDeclaration.Refused(
                        new Refusal("42P06", "E-SGC-159: declared")));
        when(this.exclusive.end(eq(end), any())).thenReturn(Optional.empty())
                .thenReturn(Optional.of(new Refusal("42704", "E-SGC-161: not declared")));
        assertThat(this.statements.describe("declare")).contains(List.of());
        assertThat(this.statements.answer("declare", SESSION, this.access)).contains(new GatewayAnswer.Completed(
                "CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA", "W-SGC-163: one\nW-SGC-163: two"));
        assertThat(this.statements.answer("declare", SESSION, this.access))
                .contains(new GatewayAnswer.Refused("42P06", "E-SGC-159: declared"));
        assertThat(this.statements.answer("end", SESSION, this.access))
                .contains(new GatewayAnswer.Completed("DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA"));
        assertThat(this.statements.answer("end", SESSION, this.access))
                .contains(new GatewayAnswer.Refused("42704", "E-SGC-161: not declared"));
    }

    // [utest -> dsn~schemas-declared-only-with-sql~1]
    @Test
    void answersARemovedStatementAndARefusedListWithTheirRefusal() {
        when(this.parser.parse("create")).thenReturn(Optional.of(CREATE));
        when(this.parser.parse("list")).thenReturn(Optional.of(new GatewayStatement.ListDeclarations()));
        when(this.declarer.run(CREATE)).thenReturn(new Refusal("0A000", "E-SGC-118: removed"));
        when(this.lister.list(eq(SESSION), any()))
                .thenReturn(new SchemaListing.Refused(new Refusal("25001", "E-SGC-30: in a transaction")));
        assertThat(this.statements.answer("create", SESSION, this.access))
                .contains(new GatewayAnswer.Refused("0A000", "E-SGC-118: removed"));
        assertThat(this.statements.answer("list", SESSION, this.access))
                .contains(new GatewayAnswer.Refused("25001", "E-SGC-30: in a transaction"));
        assertThat(this.statements.answer("SELECT 1", SESSION, this.access)).isEmpty();
    }

    // [utest -> dsn~schemas-declared-only-with-sql~1]
    @Test
    void asksTheClientsOwnSessionThroughThePlugin() {
        when(this.access.facts(Set.of("accounts"))).thenReturn(new ClientSessionFacts("teller", true, Set.of("accounts")));
        assertThat(ProtocolGatewayStatements.sessionAccess(this.access).facts(Set.of("accounts"))).satisfies(facts -> {
            assertThat(facts.role()).isEqualTo("teller");
            assertThat(facts.inTransaction()).isTrue();
            assertThat(facts.usable()).containsExactly("accounts");
        });
    }
}
