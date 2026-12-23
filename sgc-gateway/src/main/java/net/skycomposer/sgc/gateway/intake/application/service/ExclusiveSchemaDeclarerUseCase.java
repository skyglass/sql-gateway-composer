package net.skycomposer.sgc.gateway.intake.application.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Service;

import net.skycomposer.sgc.ddd.ApplicationService;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.intake.application.port.DatabaseInspector;
import net.skycomposer.sgc.gateway.intake.application.port.SchemaConfigurations;
import net.skycomposer.sgc.gateway.intake.application.port.SessionAccess;
import net.skycomposer.sgc.gateway.intake.domain.DatabaseInspection;
import net.skycomposer.sgc.gateway.intake.domain.DatabaseState;
import net.skycomposer.sgc.gateway.intake.domain.ExclusiveDeclaration;
import net.skycomposer.sgc.gateway.intake.domain.GatewayStatement;
import net.skycomposer.sgc.gateway.intake.domain.Refusal;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaDeclaration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaDeclarationDomainService;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;
import net.skycomposer.sgc.gateway.intake.domain.SessionFacts;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;

/**
 * Declares an empty schema as an exclusive replicable virtual schema on the session's reference and its subscribers,
 * ends the declaration, and keeps each database's state ({@code uc~statement-intake.exclusive-schema-declarer~1},
 * ADR-154): every database is inspected before anything is written, and the declaration is one statement, so it is
 * registered on all of them or on none.
 */
@ApplicationService
@Service
public class ExclusiveSchemaDeclarerUseCase {
    private final SchemaConfigurations configurations;
    private final DatabaseInspector inspector;
    private final LoggedAsynchronousWrites logs;
    private static final java.time.Duration END_TIMEOUT = java.time.Duration.ofSeconds(10);
    private final SchemaDeclarationDomainService rules = new SchemaDeclarationDomainService();

    /**
     * @param configurations the declarations in the configuration database
     * @param inspector      the inspector of the databases
     * @param logs           the transaction logs, whose log of a dropped declaration ends
     */
    public ExclusiveSchemaDeclarerUseCase(final SchemaConfigurations configurations,
            final DatabaseInspector inspector, final LoggedAsynchronousWrites logs) {
        this.configurations = configurations;
        this.inspector = inspector;
        this.logs = logs;
    }

    /**
     * @param statement the declaration
     * @param session   the declarer's session
     * @param access    the declarer's own session on its reference
     * @return the schema declared with each database's state and the warnings of their change capture, or the refusal
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public ExclusiveDeclaration declare(final GatewayStatement.DeclareExclusive statement,
            final ClientSession session, final SessionAccess access) {
        final SessionFacts facts = access.facts(Set.of());
        final Optional<Refusal> refused = this.rules.admit(statement, facts.inTransaction(),
                Set.copyOf(this.inspector.databases()), declared(statement.schema()));
        if (refused.isPresent()) {
            return new ExclusiveDeclaration.Refused(refused.get());
        }
        final List<DatabaseInspection> inspections = statement.databases().stream()
                .map(database -> this.inspector.inspect(database, statement.schema(), facts.role())).toList();
        final ExclusiveDeclaration decided = this.rules.declare(statement, inspections);
        if (decided instanceof final ExclusiveDeclaration.Declared declared && !this.configurations.declareExclusive(
                new SchemaConfiguration(statement.schema(), SchemaMode.EXCLUSIVE_REPLICABLE, session.reference()),
                facts.role(), declared.states())) {
            return new ExclusiveDeclaration.Refused(
                    this.rules.admit(statement, false, Set.copyOf(statement.databases()), true).orElseThrow());
        }
        return decided;
    }

    /**
     * @param statement the end of a declaration
     * @param access    the declarer's own session on its reference
     * @return the refusal; empty when the declaration ended
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public Optional<Refusal> end(final GatewayStatement.EndExclusive statement, final SessionAccess access) {
        final SessionFacts facts = access.facts(Set.of());
        final Optional<Refusal> refused = this.rules.end(statement, facts.inTransaction(),
                declared(statement.schema()));
        if (refused.isPresent()) {
            return refused;
        }
        final Optional<Refusal> notEnded = endLog(statement.schema());
        if (notEnded.isPresent()) {
            return notEnded;
        }
        return this.configurations.endExclusive(statement.schema(), facts.role()) ? Optional.empty()
                : this.rules.end(statement, false, false);
    }

    /**
     * Ends the log of the schema's declaration before the declaration goes, so no transaction of it is applied after
     * the drop; a failure keeps the declaration.
     */
    private Optional<Refusal> endLog(final String schema) {
        final Optional<SchemaConfiguration> declared = this.configurations.all().stream()
                .map(SchemaDeclaration::configuration).filter(configuration -> configuration.schema().equals(schema)
                        && configuration.mode() == SchemaMode.EXCLUSIVE_REPLICABLE)
                .findFirst();
        final Optional<String> identity = declared.flatMap(SchemaConfiguration::logIdentity);
        if (identity.isEmpty()) {
            return Optional.empty();
        }
        try {
            this.logs.end(declared.orElseThrow().reference(), schema, identity.get())
                    .get(END_TIMEOUT.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            return Optional.empty();
        } catch (final InterruptedException _) {
            Thread.currentThread().interrupt();
            return Optional.of(this.rules.logNotEnded(schema, "interrupted"));
        } catch (final java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException exception) {
            final Throwable cause = exception.getCause() == null ? exception : exception.getCause();
            return Optional.of(this.rules.logNotEnded(schema, String.valueOf(cause.getMessage())));
        }
    }

    /**
     * Inspects every database of every exclusive replicable virtual schema again and records its state.
     *
     * @return why each database that is not ready deviates, by schema and database
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public List<String> checkReadiness() {
        final List<String> problems = new ArrayList<>();
        for (final SchemaDeclaration declaration : this.configurations.all()) {
            if (declaration.configuration().mode() != SchemaMode.EXCLUSIVE_REPLICABLE) {
                continue;
            }
            final String schema = declaration.configuration().schema();
            for (final Map.Entry<String, DatabaseState> database : declaration.databases().entrySet()) {
                final DatabaseInspection inspection = this.inspector.inspect(database.getKey(), schema,
                        declaration.declaredBy());
                final DatabaseState state = this.rules.state(inspection);
                if (state != database.getValue()) {
                    this.configurations.changeState(schema, database.getKey(), state);
                }
                if (state == DatabaseState.DEVIATING) {
                    problems.add(this.rules.deviation(schema, inspection));
                } else if (state == DatabaseState.UNREACHABLE) {
                    problems.add("schema '" + schema + "' on database '" + database.getKey() + "' is unreachable");
                }
            }
        }
        problems.addAll(this.logs.halts());
        return problems;
    }

    private boolean declared(final String schema) {
        return this.configurations.all().stream().map(SchemaDeclaration::configuration)
                .anyMatch(configuration -> configuration.schema().equals(schema)
                        && configuration.mode() == SchemaMode.EXCLUSIVE_REPLICABLE);
    }
}
