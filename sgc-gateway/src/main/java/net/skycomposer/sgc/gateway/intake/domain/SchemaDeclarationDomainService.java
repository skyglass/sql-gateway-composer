package net.skycomposer.sgc.gateway.intake.domain;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.jmolecules.ddd.annotation.Service;

import net.skycomposer.sgc.errors.ErrorMessage;

/**
 * Decides what a removed declaration statement gets, and what a client sees of the declarations and registrations
 * (`dom~schema-declaration-domain-service~1`, ADR-173): a schema needs no declaration, and a listing shows a client
 * only what its role may use on its own reference.
 */
@Service
public final class SchemaDeclarationDomainService {
    /**
     * @param removed a removed declaration statement
     * @return its refusal, inside a transaction or not
     */
    // [impl -> dsn~schemas-declared-only-with-sql~1]
    public Refusal refuse(final GatewayStatement.Removed removed) {
        return new Refusal("0A000", ErrorMessage.error("E-SGC-118")
                .message("{{statement}} was removed: a schema needs no declaration.", removed.statement())
                .mitigation("Ask the DBA to create the schema with its grants. The gateway passes every schema "
                        + "through, and registers it at its first asynchronous write.")
                .toString());
    }

    /**
     * @param statement     the declaration
     * @param inTransaction whether the declarer's session is inside a transaction
     * @param known         the databases the gateway knows, by reference name
     * @param declared      whether the schema is already declared exclusive replicable
     * @return the refusal of a declaration that no database must be inspected for; empty when every database it names
     *         is to be inspected
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public Optional<Refusal> admit(final GatewayStatement.DeclareExclusive statement, final boolean inTransaction,
            final Set<String> known, final boolean declared) {
        if (inTransaction) {
            return Optional.of(insideATransaction());
        }
        final Optional<String> option = statement.option();
        if (option.isPresent()) {
            return Optional.of(new Refusal("0A000", ErrorMessage.error("E-SGC-160")
                    .message("The option {{option}} of an exclusive replicable virtual schema is not available yet.",
                            option.get())
                    .mitigation("Leave the option out: the schema starts empty, with the gateway's own transaction "
                            + "log, on PostgreSQL.")
                    .toString()));
        }
        final Optional<String> unknown = statement.databases().stream().filter(database -> !known.contains(database))
                .findFirst();
        if (unknown.isPresent()) {
            return Optional.of(new Refusal("42704", ErrorMessage.error("E-SGC-156")
                    .message("The database {{database}} is not a reference of the gateway.", unknown.get())
                    .mitigation("Name only databases configured as sgc.gateway.references.<name> with a catalog "
                            + "login, or ask the operator to configure the database first.")
                    .toString()));
        }
        if (declared) {
            return Optional.of(new Refusal("42P06", ErrorMessage.error("E-SGC-159")
                    .message("The schema {{schema}} is already declared exclusive replicable.", statement.schema())
                    .mitigation("Look at SHOW GATEWAY SCHEMAS. To declare it anew, end the declaration first with "
                            + "DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA.")
                    .toString()));
        }
        return Optional.empty();
    }

    /**
     * @param statement   the declaration
     * @param inspections one inspection per database the statement names, in its order
     * @return the schema declared, every database ready, with a warning per problem of a database's change capture; or
     *         the refusal of the first database that is not fit
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public ExclusiveDeclaration declare(final GatewayStatement.DeclareExclusive statement,
            final List<DatabaseInspection> inspections) {
        final Map<String, DatabaseState> states = new LinkedHashMap<>();
        final List<String> warnings = new java.util.ArrayList<>();
        for (final DatabaseInspection inspection : inspections) {
            final Optional<Refusal> unfit = unfit(statement.schema(), inspection);
            if (unfit.isPresent()) {
                return new ExclusiveDeclaration.Refused(unfit.get());
            }
            states.put(inspection.database(), DatabaseState.READY);
            inspection.captureProblems().forEach(problem -> warnings.add(ErrorMessage.warning("W-SGC-163")
                    .message("The change capture of schema {{schema}} on database {{database}} is not ready: "
                            + "{{problem|uq}}", statement.schema(), inspection.database(), problem)
                    .mitigation("Fix the problem before the schema's first write; the schema is declared and its "
                            + "writes are refused until its transaction log is written.")
                    .toString()));
        }
        return new ExclusiveDeclaration.Declared(statement.schema(), states, warnings);
    }

    /**
     * @param inspection the latest inspection of a database of a declared schema
     * @return the database's state: unreachable when it did not answer, deviating when another login may write the
     *         schema or the schema is gone, ready otherwise
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public DatabaseState state(final DatabaseInspection inspection) {
        if (!inspection.answered()) {
            return DatabaseState.UNREACHABLE;
        }
        return inspection.schemaHeld() && inspection.otherWriters().isEmpty() ? DatabaseState.READY
                : DatabaseState.DEVIATING;
    }

    /**
     * @param schema     the schema
     * @param inspection the latest inspection of one of its databases
     * @return why the database deviates, with the error code of another writer
     */
    public String deviation(final String schema, final DatabaseInspection inspection) {
        return otherWriters(schema, inspection).message();
    }

    /**
     * @param statement     the end of a declaration
     * @param inTransaction whether the session is inside a transaction
     * @param declared      whether the schema is declared exclusive replicable
     * @return the refusal; empty when the declaration ends
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public Optional<Refusal> end(final GatewayStatement.EndExclusive statement, final boolean inTransaction,
            final boolean declared) {
        if (inTransaction) {
            return Optional.of(insideATransaction());
        }
        return declared ? Optional.empty() : Optional.of(new Refusal("42704", ErrorMessage.error("E-SGC-161")
                .message("The schema {{schema}} is not declared exclusive replicable.", statement.schema())
                .mitigation("Look at SHOW GATEWAY SCHEMAS for the declared schemas.")
                .toString()));
    }

    private static Optional<Refusal> unfit(final String schema, final DatabaseInspection inspection) {
        if (!inspection.answered()) {
            return Optional.of(new Refusal("08001", ErrorMessage.error("E-SGC-162")
                    .message("The database {{database}} did not answer the inspection of schema {{schema}}.",
                            inspection.database(), schema)
                    .mitigation("Check that the database runs and that its catalog login is set, then run the "
                            + "statement again.")
                    .toString()));
        }
        if (!inspection.schemaHeld() || !inspection.declarerMayDeclare()) {
            return Optional.of(new Refusal("42501", ErrorMessage.error("E-SGC-155")
                    .message("The schema {{schema}} on database {{database}} cannot be declared: it does not exist "
                            + "there, or the declarer is no member of its owner role.", schema, inspection.database())
                    .mitigation("Ask the DBA to create the schema on every database it names, owned by a role whose "
                            + "only member with its privileges is the apply login, and to make the declarer a member "
                            + "of that role without its privileges.")
                    .toString()));
        }
        if (inspection.tables() > 0) {
            return Optional.of(new Refusal("55000", ErrorMessage.error("E-SGC-157")
                    .message("The schema {{schema}} on database {{database}} holds {{tables}} relations: an exclusive "
                            + "replicable virtual schema starts empty.", schema, inspection.database(),
                            inspection.tables())
                    .mitigation("Declare an empty schema. Starting from the tables of an existing schema comes with a "
                            + "later release.")
                    .toString()));
        }
        if (!inspection.otherWriters().isEmpty()) {
            return Optional.of(otherWriters(schema, inspection));
        }
        return Optional.empty();
    }

    private static Refusal otherWriters(final String schema, final DatabaseInspection inspection) {
        return new Refusal("55000", ErrorMessage.error("E-SGC-158")
                .message("The schema {{schema}} on database {{database}} may be written by {{logins}}, not only by "
                        + "the gateway's apply login.", schema, inspection.database(),
                        String.join(", ", new java.util.TreeSet<>(inspection.otherWriters())))
                .mitigation("Ask the DBA to withdraw their write privileges on the schema and its tables, and their "
                        + "membership with SET in its owner role, so that only the apply login writes it.")
                .toString());
    }

    private static Refusal insideATransaction() {
        return new Refusal("25001", ErrorMessage.error("E-SGC-30")
                .message("A gateway statement cannot run inside a transaction: the gateway's configuration cannot "
                        + "join it.")
                .mitigation("End the transaction with COMMIT or ROLLBACK, and run the statement outside a "
                        + "transaction.")
                .toString());
    }

    /**
     * @param declarations every declaration and registration
     * @param session      the client's session
     * @return the schemas whose privileges the client's session must be asked about: those of its reference, without
     *         the pass-through rows an older release left
     */
    public Set<String> candidates(final List<SchemaDeclaration> declarations, final ClientSession session) {
        return declarations.stream().map(SchemaDeclaration::configuration)
                .filter(configuration -> listable(configuration, session)).map(SchemaConfiguration::schema)
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * @param declarations every declaration and registration
     * @param session      the client's session
     * @param facts        what the client's session told about itself and the candidates
     * @return what the client sees, or the refusal of a listing inside a transaction
     */
    // [impl -> dsn~schemas-declared-only-with-sql~1]
    public SchemaListing list(final List<SchemaDeclaration> declarations, final ClientSession session,
            final SessionFacts facts) {
        if (facts.inTransaction()) {
            return new SchemaListing.Refused(insideATransaction());
        }
        return new SchemaListing.Listed(declarations.stream()
                .filter(declaration -> listable(declaration.configuration(), session))
                .filter(declaration -> facts.usable().contains(declaration.configuration().schema()))
                .sorted(Comparator.comparing(declaration -> declaration.configuration().schema()))
                .map(declaration -> new ListedSchema(declaration.configuration(),
                        Optional.of(declaration.declaredBy()).filter(facts.role()::equals),
                        declaration.declaredAt(), declaration.databases()))
                .toList());
    }

    private static boolean listable(final SchemaConfiguration configuration, final ClientSession session) {
        return configuration.mode() != SchemaMode.PASS_THROUGH && configuration.reference().equals(session.reference());
    }

    /**
     * @param schema the exclusive replicable virtual schema whose declaration was to be dropped
     * @param cause  why the instance group did not commit the end of its log
     * @return the refusal of the drop, which keeps the declaration and its log
     */
    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    public Refusal logNotEnded(final String schema, final String cause) {
        return new Refusal("57P03", ErrorMessage.error("E-SGC-176")
                .message("The declaration of the exclusive replicable virtual schema {{schema}} was not dropped: its "
                        + "transaction log could not be ended on every instance: {{cause|uq}}", schema, cause)
                .mitigation("Drop it again once the instance group and the object storage answer; the declaration "
                        + "and its log are unchanged.")
                .toString());
    }
}
