package net.skycomposer.sgc.gateway.intake.internal.adapter.protocol;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.ClientSessionFacts;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.gateway.AsynchronousOutcomes;
import net.skycomposer.sgc.gateway.DeadLetterRetries;
import net.skycomposer.sgc.gateway.intake.application.port.GatewayStatementParser;
import net.skycomposer.sgc.gateway.intake.application.port.SessionAccess;
import net.skycomposer.sgc.gateway.intake.application.service.ExclusiveSchemaDeclarerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.LongReadRunnerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.ReplicatedWritePinnerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.SchemaDeclarerUseCase;
import net.skycomposer.sgc.gateway.intake.application.service.SchemaListerUseCase;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.DatabaseState;
import net.skycomposer.sgc.gateway.intake.domain.ExclusiveDeclaration;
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
    static final List<String> COLUMNS = List.of("schema", "mode", "reference", "declared_by", "declared_at",
            "databases");

    private final GatewayStatementParser parser;
    private final SchemaDeclarerUseCase declarer;
    private final SchemaListerUseCase lister;
    private final AsynchronousOutcomes outcomes;
    private final LongReadRunnerUseCase longReads;
    private final ExclusiveSchemaDeclarerUseCase exclusive;
    private final ReplicatedWritePinnerUseCase pinner;
    private final DeadLetterRetries retries;

    @SuppressWarnings("java:S107") // one use case each
    ProtocolGatewayStatements(final GatewayStatementParser parser, final SchemaDeclarerUseCase declarer,
            final SchemaListerUseCase lister, final AsynchronousOutcomes outcomes,
            final LongReadRunnerUseCase longReads, final ExclusiveSchemaDeclarerUseCase exclusive,
            final ReplicatedWritePinnerUseCase pinner) {
        this(parser, declarer, lister, outcomes, longReads, exclusive, pinner, (reference, id, login, writes) ->
                new GatewayAnswer.Refused("0A000", "This gateway retries no dead letters."));
    }

    @SuppressWarnings("java:S107") // one use case each
    ProtocolGatewayStatements(final GatewayStatementParser parser, final SchemaDeclarerUseCase declarer,
            final SchemaListerUseCase lister, final AsynchronousOutcomes outcomes,
            final LongReadRunnerUseCase longReads, final ExclusiveSchemaDeclarerUseCase exclusive,
            final ReplicatedWritePinnerUseCase pinner, final DeadLetterRetries retries) {
        this.retries = retries;
        this.exclusive = exclusive;
        this.pinner = pinner;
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
                    case GatewayStatement.Removed _, GatewayStatement.DeclareExclusive _,
                            GatewayStatement.EndExclusive _, GatewayStatement.RetryDeadLetter _ -> List.<String>of();
                    case GatewayStatement.SubmitQuery _ -> List.of("submit_query");
                    case GatewayStatement.ShowQueryStatus _ -> LongReadRunnerUseCase.STATUS_COLUMNS;
                    case GatewayStatement.FetchQueryResult fetched -> this.longReads.resultColumns(fetched.queryId());
                    case GatewayStatement.CancelQuery _ -> List.of("cancel_query");
                    case GatewayStatement.Preview _ -> ReplicatedWritePinnerUseCase.PREVIEW_COLUMNS;
                });
    }

    Optional<GatewayAnswer> answer(final String statement, final ClientSession session,
            final ClientSessionAccess access) {
        return this.parser.parse(statement).map(parsed -> switch (parsed) {
            case final GatewayStatement.ListDeclarations _ -> listing(this.lister.list(session, sessionAccess(access)));
            case final GatewayStatement.Removed removed -> refused(this.declarer.run(removed));
            case final GatewayStatement.DeclareExclusive declared -> switch (this.exclusive.declare(declared, session,
                    sessionAccess(access))) {
                case ExclusiveDeclaration.Refused(final Refusal refusal) -> refused(refusal);
                case ExclusiveDeclaration.Declared(final String _, final Map<String, DatabaseState> _,
                        final List<String> warnings) -> new GatewayAnswer.Completed(
                                "CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA", String.join("\n", warnings));
            };
            case final GatewayStatement.EndExclusive ended -> this.exclusive.end(ended, sessionAccess(access))
                    .map(ProtocolGatewayStatements::refused)
                    .orElseGet(() -> new GatewayAnswer.Completed("DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA"));
            case GatewayStatement.ShowOutcome(final String asked, final Optional<String> waitFor) -> this.outcomes
                    .outcome(session.reference(), asked, waitFor, access);
            case GatewayStatement.RetryDeadLetter(final String transactionId) -> this.retries.retry(
                    session.reference(), transactionId, access.login().orElseGet(() -> access.facts(java.util.Set.of())
                            .role()), this.pinner.retryWrites(session, access));
            case final GatewayStatement.SubmitQuery submitted -> this.longReads.submit(submitted, session, access);
            case final GatewayStatement.ShowQueryStatus shown -> this.longReads.status(shown, access);
            case final GatewayStatement.FetchQueryResult fetched -> this.longReads.result(fetched, access);
            case final GatewayStatement.CancelQuery cancelled -> this.longReads.cancel(cancelled, access);
            case final GatewayStatement.Preview preview -> this.pinner.preview(preview.write(), session, access);
        });
    }

    private static GatewayAnswer listing(final SchemaListing listing) {
        return switch (listing) {
            case SchemaListing.Refused(final Refusal refusal) -> refused(refusal);
            case SchemaListing.Listed(final List<ListedSchema> schemas) -> new GatewayAnswer.Rows(COLUMNS,
                    schemas.stream().map(listed -> Arrays.asList(listed.configuration().schema(),
                            listed.configuration().mode().name(), listed.configuration().reference(),
                            listed.declaredBy().orElse(null), listed.declaredAt().toString(), databases(listed)))
                            .toList(), "SHOW");
        };
    }

    private static String databases(final ListedSchema listed) {
        return listed.databases().isEmpty() ? null : listed.databases().entrySet().stream()
                .map(database -> database.getKey() + ": " + database.getValue().label())
                .collect(java.util.stream.Collectors.joining(", "));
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
