package net.skycomposer.sgc.database.spi;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The client's own session on its reference database, as the plugin offers it to the gateway for one of the gateway's
 * statements: what the database says about the session and the role's privileges (ADR-173).
 */
public interface ClientSessionAccess {
    /**
     * @param schemas the schemas to ask about
     * @return the session's role, whether it is inside a transaction, and which of the schemas exist and the role may
     *         use
     * @throws IllegalStateException if the database cannot answer
     */
    ClientSessionFacts facts(Set<String> schemas);

    /** @return the role the client logged in as; empty when the plugin does not keep it */
    default Optional<String> login() {
        return Optional.empty();
    }

    /** @return the session's settings that change how values become text, which a pinned write keeps (ADR-214) */
    default SessionSettings settings() {
        return SessionSettings.none();
    }

    /** @return whether the session ran {@code SET ROLE} or {@code SET SESSION AUTHORIZATION} since its login */
    default boolean roleChanged() {
        return false;
    }

    /**
     * @return the client's login, when the gateway holds what opens another session of it: a token, or a password the
     *         client gave the gateway; empty for a password login the plugin only relayed
     */
    default Optional<LoginCredentials> keptLogin() {
        return Optional.empty();
    }

    /**
     * Runs a read of the gateway's on the client's own session, whose grants decide it.
     *
     * @param sql the read
     * @return its rows, each value as text, {@code null} for {@code NULL}
     * @throws ProviderException with the database's SQLSTATE when the database refuses it
     */
    default List<List<String>> rows(final String sql) throws ProviderException {
        throw new ProviderException("0A000", "The session cannot run the gateway's reads.", null);
    }
}
