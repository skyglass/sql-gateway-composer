package net.skycomposer.sgc.gateway.intake.domain;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.jmolecules.ddd.annotation.Service;

import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.database.spi.StatementKind;
import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * Decides the route of one analyzed statement from the configurations of the schemas it names
 * ({@code dom~statement-router-domain-service~1}, ADR-177). Every path adds its route here instead of deciding on its
 * own; a route whose path does not exist yet is refused with an error code that names the issue adding it.
 */
@Service
public final class StatementRouterDomainService {
    private static final String REPLICATE_ISSUE = "replicate-a-replicable-schema-to-a-subscriber-database";
    private static final String EXCLUSIVE_ISSUE = "accept-functions-and-triggers-in-an-exclusive-replicable-virtual-schema";

    private final String defaultReference;

    /**
     * @param defaultReference the reference database of every schema without a configuration
     */
    public StatementRouterDomainService(final String defaultReference) {
        this.defaultReference = defaultReference;
    }

    /**
     * The schemas whose configurations decide a statement's route: those it names, a name without a schema in the
     * session's schema; for a session statement, a statement outside the grammar, or one naming no relation, the
     * session's schema.
     *
     * @param analysis      the statement's analysis
     * @param sessionSchema the session's schema
     * @return the schemas, sorted by name
     */
    public SortedSet<String> schemasNamed(final StatementAnalysis analysis, final String sessionSchema) {
        final Set<RelationName> relations = analysis.kind() == StatementKind.SESSION
                || analysis.kind() == StatementKind.UNRECOGNIZED ? Set.of() : analysis.relations();
        final SortedSet<String> schemas = relations.stream()
                .map(relation -> relation.schema().orElse(sessionSchema))
                .collect(Collectors.toCollection(TreeSet::new));
        if (schemas.isEmpty()) {
            schemas.add(sessionSchema);
        }
        return schemas;
    }

    /**
     * Decides a statement's route.
     *
     * @param analysis       the statement's analysis
     * @param sessionSchema  the session's schema
     * @param configurations the configurations of the schemas it names; a schema without one is pass-through on the
     *                       default reference
     * @param mode           the write mode of the statement's transaction
     * @return the route, or the refusal with its reason
     */
    // [impl -> dsn~one-statement-router-decides-every-route~1]
    public RouteDecision route(final StatementAnalysis analysis, final String sessionSchema,
            final Map<String, SchemaConfiguration> configurations, final WriteMode mode) {
        return decide(analysis, sessionSchema, configurations, this.defaultReference, mode);
    }

    /**
     * Decides the route of a client session's statement: a schema without a configuration belongs to the session's
     * reference, and a statement on another reference than the session's is refused, since the session reaches only
     * its own.
     *
     * @param analysis       the statement's analysis
     * @param session        the session that sends it
     * @param configurations the configurations of the schemas it names
     * @param mode           the write mode of the statement's transaction
     * @return the route, or the refusal with its reason
     */
    // [impl -> dsn~one-statement-router-decides-every-route~1]
    public RouteDecision route(final StatementAnalysis analysis, final ClientSession session,
            final Map<String, SchemaConfiguration> configurations, final WriteMode mode) {
        final RouteDecision decision = decide(analysis, session.schema(), configurations, session.reference(), mode);
        return decision.reference().filter(reference -> !reference.equals(session.reference()))
                .map(reference -> RouteDecision.refused(Route.REFUSE, Optional.of(reference),
                        otherReference(reference, session.reference())))
                .orElse(decision);
    }

    /**
     * @param reference        the reference a statement names
     * @param sessionReference the reference the session is connected to
     * @return why a session may not reach another reference than its own, with its error code and mitigation
     */
    static String otherReference(final String reference, final String sessionReference) {
        return ErrorMessage.error("E-SGC-28")
                .message("The statement names schemas on the reference database {{reference}}, but the session is "
                        + "connected to {{session}}.", reference, sessionReference)
                .mitigation("Connect to the database {{reference}} for these schemas.", reference).toString();
    }

    // [impl -> dsn~synchronous-transaction-applied-alone~1]
    private RouteDecision decide(final StatementAnalysis analysis, final String sessionSchema,
            final Map<String, SchemaConfiguration> configurations, final String fallbackReference,
            final WriteMode mode) {
        final List<SchemaConfiguration> named = schemasNamed(analysis, sessionSchema).stream()
                .map(schema -> configurations.getOrDefault(schema,
                        new SchemaConfiguration(schema, SchemaMode.PASS_THROUGH, fallbackReference)))
                .toList();
        final SortedSet<String> references = named.stream().map(SchemaConfiguration::reference)
                .collect(Collectors.toCollection(TreeSet::new));
        if (references.size() > 1) {
            return RouteDecision.refused(Route.REFUSE, Optional.empty(), ErrorMessage.error("E-SGC-21")
                    .message("The statement names schemas on the reference databases {{references}}.",
                            String.join(", ", references))
                    .mitigation("Send it as separate statements, one per reference database.").toString());
        }
        final String reference = references.first();
        if (analysis.kind() == StatementKind.READ || analysis.kind() == StatementKind.SESSION) {
            return RouteDecision.passThrough(reference);
        }
        return named.stream().filter(configuration -> configuration.mode() == SchemaMode.REPLICABLE
                || configuration.mode() == SchemaMode.EXCLUSIVE_REPLICABLE)
                .min(Comparator.comparing(SchemaConfiguration::schema))
                .map(configuration -> configuration.mode() == SchemaMode.EXCLUSIVE_REPLICABLE
                        && (analysis.kind() == StatementKind.WRITE || analysis.kind() == StatementKind.DDL)
                        ? RouteDecision.replicate(reference)
                        : notAvailableYet(Route.REPLICATE, configuration.schema(), reference,
                                replicationIssue(configuration.mode())))
                .orElseGet(() -> mode == WriteMode.ASYNCHRONOUS ? RouteDecision.buffer(reference)
                        : RouteDecision.passThrough(reference));
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    private static String replicationIssue(final SchemaMode mode) {
        return mode == SchemaMode.EXCLUSIVE_REPLICABLE ? EXCLUSIVE_ISSUE : REPLICATE_ISSUE;
    }

    /**
     * @param route     the route whose path does not exist yet
     * @param schema    the schema whose statement takes it
     * @param reference the schema's reference
     * @param issue     the issue that adds the path
     * @return the refusal of the route, with its error code and mitigation
     */
    /**
     * The databases a read of an exclusive replicable virtual schema tries, in order: its subscribers first, in their
     * declared order, and then the reference, when the gateway can open the session's login again; only the reference
     * otherwise.
     *
     * @param databases  the schema's databases, the reference first
     * @param repeatable whether the gateway can open the session's login again
     * @return the databases the read tries, in order
     */
    public static List<String> readOrder(final List<String> databases, final boolean repeatable) {
        if (!repeatable || databases.size() < 2) {
            return List.of(databases.getFirst());
        }
        final List<String> order = new ArrayList<>(databases.subList(1, databases.size()));
        order.add(databases.getFirst());
        return List.copyOf(order);
    }

    public static RouteDecision notAvailableYet(final Route route, final String schema, final String reference,
            final String issue) {
        return RouteDecision.refused(route, Optional.of(reference), ErrorMessage.error("E-SGC-20")
                .message("The route {{route}} of schema {{schema}} is not available yet: it comes with the issue {{issue}}.",
                        route, schema, issue)
                .mitigation("Write to a schema without a replicable declaration until then.").toString());
    }
}
