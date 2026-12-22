package net.skycomposer.sgc.gateway.intake.domain;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.jmolecules.ddd.annotation.ValueObject;

import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.SessionSettings;

/**
 * A write into an exclusive replicable virtual schema as intake decided it (ADR-214): its rewritten text with a slot
 * per value that would differ per database, the values in slot order, and the table it writes with the privileges it
 * needs there, its route, and the session's settings that a database applies it with.
 *
 * @param rewritten  the write with its slots
 * @param values     the pinned values, in the order of their slots
 * @param target     the table it writes
 * @param privileges the privileges it needs on the table
 * @param route      its route, into the transaction log of its schema
 * @param settings   the session's settings, which every database applies it with; none when not known
 */
@ValueObject
public record PinnedWrite(String rewritten, List<PinnedValue> values, RelationName target, Set<String> privileges,
        Route route, SessionSettings settings) {

    /** Copies the values and the privileges. */
    public PinnedWrite {
        Objects.requireNonNull(rewritten, "rewritten must not be null");
        Objects.requireNonNull(target, "target must not be null");
        Objects.requireNonNull(route, "route must not be null");
        Objects.requireNonNull(settings, "settings must not be null");
        values = List.copyOf(values);
        privileges = Set.copyOf(privileges);
    }

    /** @return the pinned values as a preview shows them, separated by commas; {@code null} when there are none */
    public String pinnedValues() {
        return this.values.isEmpty() ? null
                : this.values.stream().map(PinnedValue::text).collect(Collectors.joining(", "));
    }
}
