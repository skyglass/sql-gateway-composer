package net.skycomposer.sgc.database.spi;

/**
 * What a database provider can do (ADR-151): only what the gateway's protocols use; a later feature adds its own.
 */
public enum ProviderCapability {
    /** Logs in with a password, which the database checks. */
    PASSWORD_LOGIN,
    /** Logs in with the client's OpenID access token, which the database validates. */
    TOKEN_LOGIN,
    /** Runs several statements in one transaction, committed or rolled back. */
    TRANSACTIONS,
    /** Prepares a statement once and runs it with parameters. */
    PREPARED_STATEMENTS,
    /** Runs several statements, or one prepared statement with several parameter sets, at once. */
    BATCHES,
    /** Serves its database's own wire protocol through the gateway's protocol connector. */
    NATIVE_WIRE_PROTOCOL,
    /** Captures a schema's changes from its database's own log and marks the gateway's own commits (ADR-213). */
    CHANGE_CAPTURE
}
