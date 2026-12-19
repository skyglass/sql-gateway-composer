package net.skycomposer.sgc.gateway.intake.domain;

import java.util.List;
import java.util.Objects;

import org.jmolecules.ddd.annotation.ValueObject;

/**
 * A long read as the configuration database keeps it, with the reference it runs on, its result's columns once it
 * completed, and whether its result table was dropped (ADR-144).
 *
 * @param read      the read
 * @param reference the reference it runs on
 * @param columns   its result's columns once it completed
 * @param dropped   whether its result table was dropped
 */
@ValueObject
public record StoredLongRead(LongRead read, String reference, List<String> columns, boolean dropped) {
    /** Validates the stored read. */
    public StoredLongRead {
        Objects.requireNonNull(read, "read");
        Objects.requireNonNull(reference, "reference");
        columns = List.copyOf(columns);
    }
}
