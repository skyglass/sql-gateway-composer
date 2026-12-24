package net.skycomposer.sgc.gateway.logapply.application.port;

import java.time.Duration;

import org.jmolecules.architecture.hexagonal.Port;

import net.skycomposer.sgc.database.spi.LogApplier;

/** The measurements of the apply's batches, to tune its limits (ADR-210); they refuse nothing. */
@Port
public interface ApplyMetrics {
    /**
     * @param reference the schema's reference
     * @param schema    the buffered schema
     * @param applied   what the batch did
     * @param duration  how long the batch took
     */
    void batch(String reference, String schema, LogApplier.BatchApplied applied, Duration duration);

    /**
     * @param reference the schema's reference
     * @param schema    the schema
     * @param age       how long its oldest unapplied log transaction has waited, zero for none
     */
    default void unappliedAge(final String reference, final String schema, final Duration age) {
        // measured where an adapter keeps it
    }

    /**
     * @param database the database
     * @param count    how many of its dead letters are older than the alert age
     */
    default void overdueDeadLetters(final String database, final long count) {
        // measured where an adapter keeps it
    }
}
