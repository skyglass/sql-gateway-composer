package net.skycomposer.sgc.gateway.intake.domain;

import java.util.Locale;

/** The state of one database of an exclusive replicable virtual schema (ADR-154). */
public enum DatabaseState {
    /** only the apply login may write the schema there */
    READY,
    /** the database did not answer its last inspection */
    UNREACHABLE,
    /** another login may write the schema there, or the schema is gone */
    DEVIATING;

    /** @return the state's name as {@code SHOW GATEWAY SCHEMAS} shows it, such as {@code ready} */
    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }
}
