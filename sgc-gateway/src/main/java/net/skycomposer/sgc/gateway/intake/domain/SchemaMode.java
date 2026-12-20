package net.skycomposer.sgc.gateway.intake.domain;

/**
 * How the gateway treats a schema (ADR-173).
 */
public enum SchemaMode {
    /** every statement goes unchanged to the schema's reference database */
    PASS_THROUGH,
    /** writes are buffered by the gateway ({@code buffer-asynchronous-writes-of-a-schema-in-the-gateway}) */
    BUFFERED,
    /** writes are replicated through the transaction log ({@code replicate-a-replicable-schema-to-a-subscriber-database}) */
    REPLICABLE,
    /** written only through the gateway's own transaction log on every database it names (ADR-154) */
    EXCLUSIVE_REPLICABLE
}
