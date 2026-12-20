package net.skycomposer.sgc.database.spi;

import java.util.Optional;
import java.util.Set;

/**
 * Everything database-specific of the gateway for one database, found with {@link java.util.ServiceLoader}: anyone can
 * write one, prove it with the compatibility kit, and put its jar beside the gateway (ADR-151). A reference's address
 * names its provider by its scheme, such as {@code postgresql://host:5432/bank}.
 */
public interface DatabaseProvider {
    /** @return the provider's name, which is also the scheme of its references' addresses, such as {@code postgresql} */
    String name();

    /** @return what the provider can do, so that a protocol offers only that */
    Set<ProviderCapability> capabilities();

    /**
     * Opens a session on the provider's database with the client's own login, so that the database authenticates the
     * client and its grants decide (ADR-145). The provider decides how sessions map onto connections.
     *
     * @param endpoint where the database is, and how to reach it
     * @param login    the client's own login
     * @return the session
     * @throws ProviderException with the database's SQLSTATE and message when it refuses the login
     */
    ProviderSession open(ProviderEndpoint endpoint, LoginCredentials login) throws ProviderException;

    /**
     * @return whether sessions of one login share a connection between their transactions, which the compatibility
     *         kit then proves; a session in a transaction always has its connection to itself
     */
    default boolean sharesConnectionsBetweenTransactions() {
        return false;
    }

    /** @return the provider's server of its database's own wire protocol, when it serves one (ADR-57) */
    default Optional<WireProtocolServer> wireProtocolServer() {
        return Optional.empty();
    }

    /** @return the grammar that analyzes its database's statements, when it has one (ADR-178) */
    default Optional<StatementAnalyzer> statementAnalyzer() {
        return Optional.empty();
    }

    /** @return the dialect of its database's generated tables, when it has one (ADR-72) */
    default Optional<SqlDialect> sqlDialect() {
        return Optional.empty();
    }

    /** @return the reader of the database's structures, for the checks of writes before they are buffered (ADR-208) */
    default Optional<StructureCatalog> structureCatalog() {
        return Optional.empty();
    }

    /** @return the statements that keep the results of long reads, if the plugin has them (ADR-144) */
    default Optional<ResultTables> resultTables() {
        return Optional.empty();
    }

    /** @return the applier of buffered schemas' write logs (ADR-149, ADR-210), empty when it buffers nothing */
    default Optional<LogApplier> logApplier() {
        return Optional.empty();
    }

    /** @return the reader of a schema's changes from the database's own log (ADR-213), with {@code CHANGE_CAPTURE} */
    default Optional<NativeTransactionLogReader> nativeTransactionLogReader() {
        return Optional.empty();
    }

    /** @return the marker of the gateway's own commits (ADR-212, ADR-213), with {@code CHANGE_CAPTURE} */
    default Optional<OwnCommitMarker> ownCommitMarker() {
        return Optional.empty();
    }

    /** @return the check that the database can capture a schema (ADR-213), with {@code CHANGE_CAPTURE} */
    default Optional<CaptureReadiness> captureReadiness() {
        return Optional.empty();
    }
}
