package net.skycomposer.sgc.gateway.intake.application.port;

import java.util.List;

import org.jmolecules.architecture.hexagonal.Port;

import net.skycomposer.sgc.gateway.intake.domain.DatabaseInspection;

/**
 * Inspects a schema on the databases the gateway knows, through each database's catalog login, for the declaration of
 * an exclusive replicable virtual schema (ADR-154, ADR-206).
 */
@Port
public interface DatabaseInspector {
    /** @return the databases the gateway can inspect, by reference name */
    List<String> databases();

    /**
     * @param database the database, by reference name
     * @param schema   the schema
     * @param declarer the role that declares the schema
     * @return what the database holds about the schema; unanswered when it cannot be reached
     */
    DatabaseInspection inspect(String database, String schema, String declarer);
}
