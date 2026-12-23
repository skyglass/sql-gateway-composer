package net.skycomposer.sgc.database.spi;

/**
 * What fills a slot of a pinned write: a value the gateway decides once, so that every database applies the same
 * (ADR-214). The kinds are the database's functions in neutral words; the provider names the function each slot
 * replaces.
 */
public enum SlotKind {
    /** the time the transaction was accepted, shared by every clock function of the transaction */
    ACCEPTANCE_TIME,
    /** a number drawn at random between 0 and 1 */
    DRAWN_NUMBER,
    /** a UUID drawn at random */
    DRAWN_UUID,
    /** the next value of a sequence; no provider pins it yet, a write that draws one is refused */
    SEQUENCE_VALUE,
    /** the client's own login, which the statement reads from its session */
    SESSION_LOGIN,
    /** the session's schema, which the statement reads from its session */
    SESSION_SCHEMA
}
