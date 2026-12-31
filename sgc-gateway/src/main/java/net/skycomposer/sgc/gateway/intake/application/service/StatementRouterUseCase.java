package net.skycomposer.sgc.gateway.intake.application.service;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedSet;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.database.spi.StatementKind;
import net.skycomposer.sgc.database.spi.StatementResult;
import net.skycomposer.sgc.database.spi.StatementTooComplexException;
import net.skycomposer.sgc.ddd.ApplicationService;
import net.skycomposer.sgc.errors.ErrorMessage;
import net.skycomposer.sgc.gateway.ExclusiveSchemaDatabases;
import net.skycomposer.sgc.gateway.intake.application.port.ReadPositions;
import net.skycomposer.sgc.gateway.intake.application.port.SchemaConfigurations;
import net.skycomposer.sgc.gateway.intake.application.port.StatementGrammar;
import net.skycomposer.sgc.gateway.intake.domain.ReadFloor;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;
import net.skycomposer.sgc.gateway.intake.domain.StatementRouterDomainService;

/**
 * Routes a read of an exclusive replicable virtual schema from a session of the gateway's protocol to one of the
 * schema's databases (ADR-84, {@code statement-router}): the subscribers first when the gateway can open the session's
 * login again, then the reference; the first database at or past the session's read floor and within its accepted lag
 * answers, and the answer names the database's applied position, read with its apply login just before the read, as
 * its read boundary. A subscriber that refuses the read or fails before its first row hands it to the next database
 * with one warning in the gateway's log; when no database admits the read, it waits for one up to
 * {@code sgc.gateway.intake.read-position-wait} and is refused after it.
 */
@ApplicationService
@Service
public class StatementRouterUseCase implements ReadRouter {
    /** SQLSTATE {@code object_not_in_prerequisite_state}: no database has the session's position yet. */
    static final String NOT_CAUGHT_UP = "55000";
    private static final Logger LOG = System.getLogger(StatementRouterUseCase.class.getName());
    private static final Duration POLL = Duration.ofMillis(20);
    /** The fallbacks warned about once each, by database, role, and SQLSTATE; bounded, as it only quiets the log. */
    private static final int WARNED_FALLBACKS = 1_000;

    private final StatementGrammar grammar;
    private final SchemaConfigurations configurations;
    private final ExclusiveSchemaDatabases databases;
    private final ReadPositions positions;
    private final StatementRouterDomainService router;
    private final Duration wait;
    private final Set<List<String>> warned = ConcurrentHashMap.newKeySet();

    /**
     * @param grammar          the reference database's grammar
     * @param configurations   the schemas' configurations
     * @param databases        the databases of each exclusive replicable virtual schema
     * @param positions        the databases' applied positions and the logs' heads
     * @param defaultReference the reference of a schema without a configuration
     * @param wait             how long a read waits for a database at its position
     */
    public StatementRouterUseCase(final StatementGrammar grammar, final SchemaConfigurations configurations,
            final ExclusiveSchemaDatabases databases, final ReadPositions positions,
            @Value("${sgc.gateway.default-reference}") final String defaultReference,
            @Value("${sgc.gateway.intake.read-position-wait:5s}") final Duration wait) {
        this.grammar = grammar;
        this.configurations = configurations;
        this.databases = databases;
        this.positions = positions;
        this.router = new StatementRouterDomainService(defaultReference);
        this.wait = wait;
    }

    /**
     * A read the gateway routes.
     *
     * @param schema    the exclusive replicable virtual schema it reads
     * @param reference the schema's reference
     * @param order     the databases it tries, in order
     */
    public record Plan(String schema, String reference, List<String> order) {
        /** Keeps the order unchangeable. */
        public Plan {
            order = List.copyOf(order);
        }
    }

    /**
     * What a routed read answered.
     *
     * @param result   the read's result
     * @param database the database that answered it
     * @param boundary the database's applied position just before the read: the read boundary
     */
    public record Answer(StatementResult result, String database, long boundary) {
    }

    /** Runs the read on one of the schema's databases. */
    @FunctionalInterface
    public interface Reader {
        /**
         * @param database the database
         * @return the read's result
         * @throws ProviderException when the database refuses the read or fails before its first row
         */
        StatementResult read(String database) throws ProviderException;
    }

    /**
     * @param sql           the statement
     * @param sessionSchema the session's schema
     * @param repeatable    whether the gateway can open the session's login again
     * @return the routed read; empty when the statement is not a read of one exclusive replicable virtual schema
     */
    @Override
    public Optional<Plan> plan(final String sql, final String sessionSchema, final boolean repeatable) {
        final StatementAnalysis analysis;
        try {
            analysis = this.grammar.analyze(sql);
        } catch (final StatementTooComplexException _) {
            return Optional.empty();
        }
        if (analysis.kind() != StatementKind.READ) {
            return Optional.empty();
        }
        final SortedSet<String> schemas = this.router.schemasNamed(analysis, sessionSchema);
        if (schemas.size() != 1) {
            return Optional.empty();
        }
        final String schema = schemas.first();
        final Map<String, SchemaConfiguration> configured = this.configurations.find(schemas);
        final SchemaConfiguration configuration = configured.get(schema);
        if (configuration == null || configuration.mode() != SchemaMode.EXCLUSIVE_REPLICABLE) {
            return Optional.empty();
        }
        final List<String> declared = this.databases.databases().get(schema);
        if (declared == null || declared.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Plan(schema, configuration.reference(),
                StatementRouterDomainService.readOrder(declared, repeatable)));
    }

    /**
     * @param plan        the routed read
     * @param floor       the session's read floor
     * @param acceptedLag the most lag, in transactions, the session accepts; empty for any
     * @param role        the session's role, for the warning of a fallback
     * @param afterWrite  whether the session wrote since its last routed read, so the floor first rises to the
     *                    reference's applied position, which includes every write the session was answered
     * @param reader      runs the read on a database
     * @return the answer and its read boundary
     * @throws ProviderException when the reference refuses the read, or no database admits it within the wait
     */
    // [impl -> dsn~read-write-routing~1]
    @Override
    public Answer read(final Plan plan, final ReadFloor sessionFloor, final OptionalLong acceptedLag,
            final String role, final boolean afterWrite, final Reader reader) throws ProviderException {
        final ReadFloor floor = afterWrite ? applied(plan.reference(), plan.schema()).stream()
                .mapToObj(sessionFloor::raisedTo).findFirst().orElse(sessionFloor) : sessionFloor;
        final long deadline = System.nanoTime() + this.wait.toNanos();
        while (true) {
            final long head = acceptedLag.isPresent() ? this.positions.head(plan.reference(), plan.schema()) : 0;
            for (final String database : plan.order()) {
                final OptionalLong applied = applied(database, plan.schema());
                if (applied.isEmpty() || !floor.admits(applied.getAsLong(), Math.max(head, applied.getAsLong()),
                        acceptedLag)) {
                    continue;
                }
                if (database.equals(plan.reference())) {
                    return new Answer(reader.read(database), database, applied.getAsLong());
                }
                try {
                    return new Answer(reader.read(database), database, applied.getAsLong());
                } catch (final ProviderException refused) {
                    fellBack(database, role, refused);
                }
            }
            if (System.nanoTime() >= deadline) {
                throw new ProviderException(NOT_CAUGHT_UP, ErrorMessage.error("E-SGC-187")
                        .message("No database of schema {{schema}} applied position {{position}} within the accepted "
                                + "lag of the session after {{wait}}.", plan.schema(), floor.position(), this.wait)
                        .mitigation("Send the read again once the apply caught up, accept more lag with "
                                + "maxReadLagTransactions, or check the apply of the schema's databases.")
                        .toString(), null);
            }
            pause();
        }
    }

    private OptionalLong applied(final String database, final String schema) {
        try {
            return OptionalLong.of(this.positions.applied(database, schema));
        } catch (final ProviderException _) {
            return OptionalLong.empty();
        }
    }

    private void fellBack(final String database, final String role, final ProviderException refused) {
        final List<String> key = List.of(database, role, String.valueOf(refused.sqlState()));
        if (this.warned.size() < WARNED_FALLBACKS && this.warned.add(key)) {
            LOG.log(Level.WARNING, () -> ErrorMessage.warning("W-SGC-186")
                    .message("Database {{database}} did not answer a read of role {{role}} with SQLSTATE {{sqlState}}; "
                            + "the next database of its schema answered it.", database, role, refused.sqlState())
                    .mitigation("Grant role {{role}} the same privileges on {{database}} as on the reference, or "
                            + "check that {{database}} answers.", role, database, database)
                    .toString());
        }
    }

    private static void pause() throws ProviderException {
        try {
            Thread.sleep(POLL);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ProviderException(NOT_CAUGHT_UP, "The read was interrupted while it waited.", interrupted);
        }
    }
}
