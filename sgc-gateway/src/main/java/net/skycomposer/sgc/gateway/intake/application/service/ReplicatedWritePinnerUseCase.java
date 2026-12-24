package net.skycomposer.sgc.gateway.intake.application.service;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import net.skycomposer.sgc.database.spi.ClientSessionAccess;
import net.skycomposer.sgc.database.spi.GatewayAnswer;
import net.skycomposer.sgc.database.spi.LogApplier;
import net.skycomposer.sgc.database.spi.SessionSearchPath;
import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.database.spi.StatementKind;
import net.skycomposer.sgc.database.spi.StatementTooComplexException;
import net.skycomposer.sgc.ddd.ApplicationService;
import net.skycomposer.sgc.gateway.AsynchronousWrites;
import net.skycomposer.sgc.gateway.DeadLetterRetries;
import net.skycomposer.sgc.gateway.IntakeChecks;
import net.skycomposer.sgc.gateway.intake.application.port.GatewayWriters;
import net.skycomposer.sgc.gateway.intake.application.port.PinRefusals;
import net.skycomposer.sgc.gateway.intake.application.port.SchemaConfigurations;
import net.skycomposer.sgc.gateway.intake.application.port.StatementGrammar;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.PinDecision;
import net.skycomposer.sgc.gateway.intake.domain.Route;
import net.skycomposer.sgc.gateway.intake.domain.RouteDecision;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.StatementRouterDomainService;
import net.skycomposer.sgc.gateway.intake.domain.WriteMode;

/**
 * Previews a client's write ({@code uc~statement-intake.replicated-write-pinner~1}, ADR-214): the client sends it with
 * the leading marker {@code /* sgc: preview *}{@code /} and gets one row with its route, its refusal, its rewritten
 * text with a slot per pinned value, the pinned values, and the session's settings; the write is neither run nor
 * kept. A preview of a write into an exclusive replicable virtual schema is refused when the write itself would be.
 * Writes that are sent are pinned and refused by {@link StatementForwarderUseCase}.
 */
@ApplicationService
@Service
public class ReplicatedWritePinnerUseCase {
    /** The columns of a preview's row. */
    public static final List<String> PREVIEW_COLUMNS = List.of("route", "refusal", "rewritten_statement",
            "pinned_values", "session_settings");

    private final StatementGrammar grammar;
    private final SchemaConfigurations configurations;
    private final IntakeChecks checks;
    private final StatementRouterDomainService router;
    private final ExclusiveWritePins pins;
    private final AsynchronousWrites writes;

    @SuppressWarnings("java:S107") // one port each
    ReplicatedWritePinnerUseCase(final StatementGrammar grammar, final SchemaConfigurations configurations,
            final GatewayWriters writers, final PinRefusals refusals, final IntakeChecks checks,
            @Value("${sgc.gateway.default-reference}") final String defaultReference,
            final AsynchronousWrites writes) {
        this.writes = writes;
        this.grammar = grammar;
        this.configurations = configurations;
        this.checks = checks;
        this.router = new StatementRouterDomainService(defaultReference);
        this.pins = new ExclusiveWritePins(grammar, writers, refusals);
    }

    /**
     * @param write   the write, without the preview marker
     * @param session the session that previews it
     * @param access  the client's own session, which names its login and settings
     * @return the preview's row, or the refusal the write itself would get
     */
    // [impl -> dsn~provider-rewrites-writes-into-typed-slots~1]
    public GatewayAnswer preview(final String write, final ClientSession session, final ClientSessionAccess access) {
        final StatementAnalysis analysis;
        try {
            analysis = this.grammar.analyze(write);
        } catch (final StatementTooComplexException tooComplex) {
            return this.checks.tooComplex(tooComplex);
        }
        final SortedSet<String> schemas = this.router.schemasNamed(analysis, session.schema());
        final Map<String, SchemaConfiguration> configured = this.configurations.find(schemas);
        final RouteDecision decision = this.router.route(analysis, session, configured, WriteMode.SYNCHRONOUS);
        final SessionSettings sessionSettings = access.settings();
        final String settings = sessionSettings.values().isEmpty() ? null : sessionSettings.text();
        final Optional<String> exclusive = analysis.kind() == StatementKind.WRITE
                && decision.route() == Route.REPLICATE ? ExclusiveWritePins.exclusiveSchema(configured)
                        : Optional.empty();
        if (exclusive.isEmpty()) {
            return row(decision.route().name(), decision.refusal().orElse(null), write, null, settings);
        }
        final String login = access.login().orElseGet(() -> access.facts(Set.of()).role());
        return switch (this.pins.decide(write, analysis, exclusive.get(), session, login, sessionSettings)) {
            case PinDecision.Refused(_, final var refusal) ->
                new GatewayAnswer.Refused(refusal.sqlState(), refusal.message());
            case PinDecision.Pinned(final var pinned) -> row(Route.REPLICATE.name(), null, pinned.rewritten(),
                    pinned.pinnedValues(), settings);
        };
    }

    /**
     * @param session the administrator's session
     * @param access  the administrator's own session, which names its login and settings
     * @return admits each write of a retried dead letter as the administrator's own write into the schema, with the
     *         refusal that write would get, and appends the writes as one transaction under the retry's key
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public DeadLetterRetries.RetryWrites retryWrites(final ClientSession session, final ClientSessionAccess access) {
        final String login = access.login().orElseGet(() -> access.facts(Set.of()).role());
        return (schema, searchPath, retried, key) -> {
            for (final LogApplier.Write write : retried) {
                final StatementAnalysis analysis;
                try {
                    analysis = this.grammar.analyze(write.sql());
                } catch (final StatementTooComplexException tooComplex) {
                    return AsynchronousWrites.Appended.refused(this.checks.tooComplex(tooComplex));
                }
                if (this.pins.decide(write.sql(), analysis, schema, session, login,
                        access.settings()) instanceof PinDecision.Refused(_, final var refusal)) {
                    return AsynchronousWrites.Appended.refused(new GatewayAnswer.Refused(refusal.sqlState(),
                            refusal.message()));
                }
            }
            final List<String> path = searchPath(searchPath);
            return this.writes.append(new AsynchronousWrites.AsynchronousTransaction(session.reference(), schema,
                    retried.stream().map(write -> new AsynchronousWrites.Write(write.sql(), write.parameters(),
                            new java.util.TreeMap<>())).toList(), Optional.of(key),
                    new SessionSearchPath(path.getFirst(), path), login, Optional.empty(), Optional.empty(), false,
                    Optional.ofNullable(this.configurations.find(Set.of(schema)).get(schema))
                            .flatMap(SchemaConfiguration::logIdentity)));
        };
    }

    /** @return the schemas of a search path as the log keeps it, such as {@code "bank", public} */
    static List<String> searchPath(final String searchPath) {
        return Arrays.stream(searchPath.split(",")).map(String::strip).map(schema -> schema.startsWith("\"")
                && schema.endsWith("\"") && schema.length() > 1 ? schema.substring(1, schema.length() - 1)
                        .replace("\"\"", "\"") : schema).toList();
    }

    private static GatewayAnswer row(final String route, final String refusal, final String rewritten,
            final String pinned, final String settings) {
        return new GatewayAnswer.Rows(PREVIEW_COLUMNS, List.of(Arrays.asList(route, refusal, rewritten, pinned,
                settings)), "SELECT 1");
    }
}
