package net.skycomposer.sgc.gateway.intake.internal.adapter.protocol;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.ClientSessionFacts;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.gateway.AsynchronousOutcomes;
import net.skycomposer.sgc.gateway.intake.application.port.GatewayStatementParser;
import net.skycomposer.sgc.gateway.intake.application.port.SessionAccess;
import net.skycomposer.sgc.gateway.intake.application.service.LongReadRunnerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.SchemaDeclarerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.SchemaListerUseCase;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.GatewayStatement;
import net.skycomposer.sgc.gateway.intake.domain.Refusal;
import net.skycomposer.sgc.gateway.intake.domain.ListedSchema;
import net.skycomposer.sgc.gateway.intake.domain.SchemaListing;
import net.skycomposer.sgc.gateway.intake.domain.SessionFacts;

/**
 * Answers the gateway's own statements in a protocol session (ADR-66, ADR-173): it recognizes them with the gateway's
 * grammar, runs the use case of each, and turns its outcome into a database-neutral answer that the plugin writes in
 * its protocol.
 */
final class ProtocolGatewayStatements {
    static final List<String> COLUMNS = List.of("schema", "mode", "reference", "declared_by", "declared_at");

    private final GatewayStatementParser parser;
    private final SchemaDeclarerUseCase declarer;
    private final SchemaListerUseCase lister;
    private final AsynchronousOutcomes outcomes;
    private final LongReadRunnerUseCase longReads;

    ProtocolGatewayStatements(final GatewayStatementParser parser, final SchemaDeclarerUseCase declarer,
            final SchemaListerUseCase lister, final AsynchronousOutcomes outcomes,
            final LongReadRunnerUseCase longReads) {
        this.parser = parser;
        this.declarer = declarer;
        this.lister = lister;
        this.outcomes = outcomes;
        this.longReads = longReads;
    }

    Optional<List<String>> describe(final String statement) {
        if (!this.parser.mayBeGatewayStatement(statement)) {
            return Optional.empty();
        }
        return this.parser.parse(statement)
                .map(parsed -> switch (parsed) {
                    case GatewayStatement.ListDeclarations _ -> COLUMNS;
                    case GatewayStatement.ShowOutcome _ -> AsynchronousOutcomes.COLUMNS;
                    case GatewayStatement.Removed _ -> List.<String>of();
                    case GatewayStatement.SubmitQuery _ -> List.of("submit_query");
                    case GatewayStatement.ShowQueryStatus _ -> LongReadRunnerUseCase.STATUS_COLUMNS;
                    case GatewayStatement.FetchQueryResult fetched -> this.longReads.resultColumns(fetched.queryId());
                    case GatewayStatement.CancelQuery _ -> List.of("cancel_query");
                });
    }

    Optional<GatewayAnswer> answer(final String statement, final ClientSession session,
            final ClientSessionAccess access) {
        return this.parser.parse(statement).map(parsed -> switch (parsed) {
            case final GatewayStatement.ListDeclarations _ -> listing(this.lister.list(session, sessionAccess(access)));
            case final GatewayStatement.Removed removed -> refused(this.declarer.run(removed));
            case GatewayStatement.ShowOutcome(final String asked, final Optional<String> waitFor) -> this.outcomes
                    .outcome(session.reference(), asked, waitFor, access);
            case final GatewayStatement.SubmitQuery submitted -> this.longReads.submit(submitted, session, access);
            case final GatewayStatement.ShowQueryStatus shown -> this.longReads.status(shown, access);
            case final GatewayStatement.FetchQueryResult fetched -> this.longReads.result(fetched, access);
            case final GatewayStatement.CancelQuery cancelled -> this.longReads.cancel(cancelled, access);
        });
    }

    private static GatewayAnswer listing(final SchemaListing listing) {
        return switch (listing) {
            case SchemaListing.Refused(final Refusal refusal) -> refused(refusal);
            case SchemaListing.Listed(final List<ListedSchema> schemas) -> new GatewayAnswer.Rows(COLUMNS,
                    schemas.stream().map(listed -> Arrays.asList(listed.configuration().schema(),
                            listed.configuration().mode().name(), listed.configuration().reference(),
                            listed.declaredBy().orElse(null), listed.declaredAt().toString()))
                            .toList(), "SHOW");
        };
    }

    private static GatewayAnswer refused(final Refusal refusal) {
        return new GatewayAnswer.Refused(refusal.sqlState(), refusal.message());
    }

    static SessionAccess sessionAccess(final ClientSessionAccess access) {
        return schemas -> {
            final ClientSessionFacts facts = access.facts(schemas);
            return new SessionFacts(facts.role(), facts.inTransaction(), facts.usable());
        };
    }
}
