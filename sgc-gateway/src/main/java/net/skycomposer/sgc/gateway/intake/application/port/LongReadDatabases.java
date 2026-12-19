package net.skycomposer.sgc.gateway.intake.application.port;

import java.util.Optional;

import org.jmolecules.architecture.hexagonal.Port;

import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.ResultTables;

/** The reference databases as long reads use them (ADR-144). */
@Port
public interface LongReadDatabases {
    /**
     * @param reference the reference
     * @return the statements of its plugin that keep results, empty when its plugin has none
     */
    Optional<ResultTables> tables(String reference);

    /**
     * @param reference the reference
     * @param login     the client's own login
     * @return a second session of the client's login, for one read
     * @throws ProviderException when the database refuses it
     */
    ProviderSession open(String reference, LoginCredentials login) throws ProviderException;

    /**
     * Drops a result table with the reference's apply login, which owns the schema of the results.
     *
     * @param reference the reference
     * @param schema    the schema of the results
     * @param table     the result table
     * @return whether the reference has an apply login to drop it with
     * @throws ProviderException when the database refuses it
     */
    boolean drop(String reference, String schema, String table) throws ProviderException;
}
