package net.skycomposer.sgc.gateway.intake.application.port;

import org.jmolecules.architecture.hexagonal.Port;

import net.skycomposer.sgc.database.spi.ProviderException;

/** The positions a routed read of an exclusive replicable virtual schema is decided by (ADR-84). */
@Port
public interface ReadPositions {
    /**
     * Reads a database's applied position of a schema with the database's apply login, as it is committed now.
     *
     * @param database the database
     * @param schema   the schema
     * @return its applied position
     * @throws ProviderException when the database does not answer or has no apply login
     */
    long applied(String database, String schema) throws ProviderException;

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @return the last position of the schema's transaction log, as the instance group knows it
     */
    long head(String reference, String schema);
}
