package net.skycomposer.sgc.gateway.writeintake.internal.adapter.intake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.ClientSessionFacts;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.gateway.AsynchronousOutcomes;
import net.skycomposer.sgc.gateway.writeintake.application.service.AsynchronousOutcomeReporterUseCase;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousOutcome;
import net.skycomposer.sgc.gateway.writeintake.domain.OutcomeReport;

class WriteIntakeAsynchronousOutcomesTest {
    private final AsynchronousOutcomeReporterUseCase reporter = mock(AsynchronousOutcomeReporterUseCase.class);
    private final ClientSessionAccess access = mock(ClientSessionAccess.class);
    private final WriteIntakeAsynchronousOutcomes outcomes = new WriteIntakeAsynchronousOutcomes(this.reporter);

    // [utest -> dsn~buffered-asynchronous-writes~1]
    @Test
    @SuppressWarnings("unchecked")
    void answersOneRowPerOutcomeWithItsRowCountsAsTextAndAsksTheClientsOwnSession() {
        when(this.access.facts(Set.of("transfers"))).thenReturn(new ClientSessionFacts("teller", false,
                Set.of("transfers")));
        when(this.reporter.retriedAs("rewind-bank", "t-2")).thenReturn(Optional.of("t-9"));
        when(this.reporter.report(eq("rewind-bank"), eq("pay-1"), eq(Optional.empty()), any()))
                .thenAnswer(invocation -> {
                    final Function<Set<String>, AsynchronousOutcomeReporterUseCase.AskingSession> session =
                            invocation.getArgument(3);
                    assertThat(session.apply(Set.of("transfers"))).isEqualTo(
                            new AsynchronousOutcomeReporterUseCase.AskingSession("teller", false,
                                    Set.of("transfers")));
                    return new OutcomeReport.Listed(List.of(
                            new AsynchronousOutcome("transfers", 3, "t-1", AsynchronousOutcome.State.APPLIED,
                                    List.of(1L, 0L), Optional.empty(), Optional.empty()),
                            new AsynchronousOutcome("transfers", 4, "t-2", AsynchronousOutcome.State.DEAD_LETTER,
                                    List.of(), Optional.of("23505"), Optional.of("W-SGC-97"))));
                });
        assertThat(this.outcomes.outcome("rewind-bank", "pay-1", Optional.empty(), this.access))
                .isEqualTo(new GatewayAnswer.Rows(AsynchronousOutcomes.COLUMNS, List.of(
                        Arrays.asList("transfers", "3", "t-1", "applied", "1,0", null, null, null),
                        Arrays.asList("transfers", "4", "t-2", "dead letter", null, "23505", "W-SGC-97", "t-9")),
                "SHOW"));
    }

    @Test
    void answersARefusalWithItsSqlState() {
        when(this.reporter.report(eq("rewind-bank"), eq("pay-1"), eq(Optional.of("soon")), any()))
                .thenReturn(OutcomeReport.invalidWait("soon"));
        assertThat(this.outcomes.outcome("rewind-bank", "pay-1", Optional.of("soon"), this.access))
                .isInstanceOfSatisfying(GatewayAnswer.Refused.class,
                        refused -> assertThat(refused.sqlState()).isEqualTo("22007"));
    }
}
