package net.skycomposer.sgc.gateway.intake.domain;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.jmolecules.ddd.annotation.ValueObject;

/**
 * What the gateway found on one database about a schema to declare exclusive, through the database's catalog login
 * (ADR-154, ADR-173).
 *
 * @param database           the database's reference name
 * @param answered           whether the database answered
 * @param schemaHeld         whether the database holds the schema
 * @param declarerMayDeclare whether the declarer is a member of the schema's owner role
 * @param tables             how many relations the schema holds
 * @param otherWriters       the logins other than the apply login that may write the schema
 * @param captureProblems    the problems of the database's change capture, each with its error code
 */
@ValueObject
public record DatabaseInspection(String database, boolean answered, boolean schemaHeld, boolean declarerMayDeclare,
        int tables, Set<String> otherWriters, List<String> captureProblems) {
    /** Validates the inspection and copies its sets. */
    public DatabaseInspection {
        Objects.requireNonNull(database, "database");
        otherWriters = Set.copyOf(otherWriters);
        captureProblems = List.copyOf(captureProblems);
    }

    /**
     * @param database the database
     * @return the inspection of a database that did not answer
     */
    public static DatabaseInspection unanswered(final String database) {
        return new DatabaseInspection(database, false, false, false, 0, Set.of(), List.of());
    }

    /**
     * @param database the database
     * @return the inspection of a database that does not hold the schema
     */
    public static DatabaseInspection withoutSchema(final String database) {
        return new DatabaseInspection(database, true, false, false, 0, Set.of(), List.of());
    }
}
