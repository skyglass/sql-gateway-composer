package net.skycomposer.sgc.gateway.intake.application.port;

import java.util.Optional;
import java.util.Set;

import org.jmolecules.architecture.hexagonal.Port;

import net.skycomposer.sgc.database.spi.RelationName;

/** Asks a reference whether a client may write a table of an exclusive replicable virtual schema (ADR-154). */
@Port
public interface GatewayWriters {
    /**
     * @param reference  the reference the write goes to
     * @param login      the client's own login
     * @param table      the table, with its schema
     * @param privileges the privileges the write needs on it
     * @return whether the login is a member, without the role's privileges, of a role that holds them; empty when the
     *         reference cannot be asked
     */
    Optional<Boolean> mayWrite(String reference, String login, RelationName table, Set<String> privileges);

    /**
     * @param reference the reference the structure change goes to
     * @param login     the client's own login
     * @param schema    the exclusive replicable virtual schema
     * @return whether the login is a member of the schema's owner role; empty when the reference cannot be asked
     */
    default Optional<Boolean> mayChangeStructure(final String reference, final String login, final String schema) {
        return Optional.empty();
    }
}
