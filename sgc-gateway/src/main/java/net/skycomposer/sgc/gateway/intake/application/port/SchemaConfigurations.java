package net.skycomposer.sgc.gateway.intake.application.port;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jmolecules.architecture.hexagonal.Port;

import net.skycomposer.sgc.gateway.intake.domain.DatabaseState;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaDeclaration;

/**
 * The schema configurations in the configuration database, read by every transaction with no cache, so a change
 * routes the next statement on every instance (ADR-52, ADR-173).
 */
@Port
public interface SchemaConfigurations {
    /**
     * @param schemas the schemas to look up, at least one
     * @return the configuration of each schema that has one, by schema
     */
    Map<String, SchemaConfiguration> find(Set<String> schemas);

    /**
     * Saves a schema's configuration and records the change in its audit, in one statement.
     *
     * @param configuration the configuration
     * @param changedBy     who changed it
     */
    void save(SchemaConfiguration configuration, String changedBy);

    /**
     * Declares a schema, with its audit row, in one statement, unless it is declared already; a buffered schema is
     * registered this way at its first asynchronous write (ADR-149).
     *
     * @param configuration how the gateway treats the schema
     * @param declaredBy    the role that declares it
     * @return whether it was declared; {@code false} when another declaration came first
     */
    boolean declare(SchemaConfiguration configuration, String declaredBy);

    /**
     * Removes the pass-through declarations an older release wrote, each with its audit row, in one statement; a
     * schema needs no declaration (ADR-173).
     *
     * @param removedBy who removes them, such as {@code gateway start}
     * @return how many were removed
     */
    int removePassThroughDeclarations(String removedBy);

    /** @return every declaration and registration, by schema name, read from the database */
    List<SchemaDeclaration> all();

    /**
     * Declares an exclusive replicable virtual schema with its empty structure version, the state of each database, and
     * its audit row, in one statement, unless the schema is declared already (ADR-154).
     *
     * @param configuration the schema, its mode, and the session's reference
     * @param declaredBy    the role that declares it
     * @param databases     each database's state, in the statement's order
     * @return whether it was declared; {@code false} when another declaration came first
     */
    boolean declareExclusive(SchemaConfiguration configuration, String declaredBy, Map<String, DatabaseState> databases);

    /**
     * Ends the declaration of an exclusive replicable virtual schema, with its audit row, in one statement.
     *
     * @param schema  the schema
     * @param endedBy the role that ends it
     * @return whether it was declared
     */
    boolean endExclusive(String schema, String endedBy);

    /**
     * @param schema   an exclusive replicable virtual schema
     * @param database one of its databases
     * @param state    the database's state found by its latest inspection
     */
    void changeState(String schema, String database, DatabaseState state);
}
