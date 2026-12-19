package net.skycomposer.sgc.gateway.intake.domain;

import java.time.Instant;
import java.util.Objects;

import org.jmolecules.ddd.annotation.ValueObject;

/**
 * The lease of the gateway instance that took a long read and runs it: the read fails when the lease ends unrenewed.
 *
 * @param instance the instance
 * @param until    when the lease ends unless the instance renews it
 */
@ValueObject
public record LongReadLease(String instance, Instant until) {
    /** Validates the lease. */
    public LongReadLease {
        Objects.requireNonNull(instance, "instance");
        Objects.requireNonNull(until, "until");
    }
}
