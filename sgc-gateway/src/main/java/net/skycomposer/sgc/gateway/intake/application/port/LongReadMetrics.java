package net.skycomposer.sgc.gateway.intake.application.port;

import java.time.Duration;

import org.jmolecules.architecture.hexagonal.Port;

import net.skycomposer.sgc.gateway.intake.domain.LongReadState;

/**
 * Measures the long reads of this instance: how they ended and how long they ran
 * ({@code sgc.gateway.long-read.ended}, {@code sgc.gateway.long-read.run-time}), how large their results were
 * ({@code sgc.gateway.long-read.result-size}), and how many results expired ({@code sgc.gateway.long-read.expired}).
 */
@Port
public interface LongReadMetrics {
    /**
     * @param state   how the read ended: completed, failed, or cancelled
     * @param runTime how long it ran on the database, zero when it never started
     */
    void ended(LongReadState state, Duration runTime);

    /** @param bytes the size of a result the database measured */
    void resultSize(double bytes);

    /** Counts a result that expired. */
    void expired();
}
