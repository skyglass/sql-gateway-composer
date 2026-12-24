package net.skycomposer.sgc.gateway.writeintake.internal.adapter.intake;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import org.jmolecules.architecture.hexagonal.PrimaryAdapter;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.ClientSessionFacts;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.gateway.AsynchronousOutcomes;
import net.skycomposer.sgc.gateway.writeintake.application.service.AsynchronousOutcomeReporterUseCase;
import net.skycomposer.sgc.gateway.writeintake.domain.AsynchronousOutcome;
import net.skycomposer.sgc.gateway.writeintake.domain.OutcomeReport;

/** Answers the statement intake's {@code SHOW GATEWAY OUTCOME} with the write intake's outcome reporter. */
@PrimaryAdapter
@Component
class WriteIntakeAsynchronousOutcomes implements AsynchronousOutcomes {
    private final AsynchronousOutcomeReporterUseCase reporter;

    WriteIntakeAsynchronousOutcomes(final AsynchronousOutcomeReporterUseCase reporter) {
        this.reporter = reporter;
    }

    @Override
    public GatewayAnswer outcome(final String reference, final String asked, final Optional<String> wait,
            final ClientSessionAccess access) {
        final OutcomeReport report = this.reporter.report(reference, asked, wait, schemas -> {
            final ClientSessionFacts facts = access.facts(schemas);
            return new AsynchronousOutcomeReporterUseCase.AskingSession(facts.role(), facts.inTransaction(),
                    facts.usable());
        });
        return switch (report) {
            case OutcomeReport.Refused(final String sqlState, final String message) ->
                new GatewayAnswer.Refused(sqlState, message);
            case OutcomeReport.Listed(final List<AsynchronousOutcome> outcomes) -> new GatewayAnswer.Rows(COLUMNS,
                    outcomes.stream().map(outcome -> row(outcome, outcome.state() == AsynchronousOutcome.State.DEAD_LETTER
                            ? this.reporter.retriedAs(reference, outcome.transactionId()) : Optional.empty()))
                            .toList(), "SHOW");
        };
    }

    private static List<String> row(final AsynchronousOutcome outcome, final Optional<String> retriedAs) {
        return Arrays.asList(outcome.schema(), Long.toString(outcome.position()), outcome.transactionId(),
                outcome.state().text(),
                outcome.rowCounts().isEmpty() ? null
                        : outcome.rowCounts().stream().map(String::valueOf).collect(Collectors.joining(",")),
                outcome.sqlState().orElse(null), outcome.errorCode().orElse(null), retriedAs.orElse(null));
    }
}
