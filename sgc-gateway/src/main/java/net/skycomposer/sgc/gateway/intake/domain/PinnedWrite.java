package net.skycomposer.sgc.gateway.intake.domain;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.jmolecules.ddd.annotation.ValueObject;

import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.database.spi.SlotKind;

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

    /**
     * Decides the values of the write's slots once (ADR-214): each drawn value is drawn now, each session value is the
     * session's, and the acceptance time is left for the transaction log, which gives it when it takes the write.
     *
     * @param own    the write's own bound parameters, which come before its slots
     * @param random where drawn values come from
     * @return the parameters of the rewritten write, in slot order, {@code null} for the acceptance time
     */
    // [impl -> dsn~provider-rewrites-writes-into-typed-slots~1]
    public List<String> parameters(final List<String> own, final java.util.random.RandomGenerator random) {
        final int size = Math.max(own.size(), this.values.stream().mapToInt(PinnedValue::slot).max().orElse(0));
        final List<String> parameters = new java.util.ArrayList<>(java.util.Collections.nCopies(size, null));
        for (int index = 0; index < own.size(); ++index) {
            parameters.set(index, own.get(index));
        }
        for (final PinnedValue value : this.values) {
            parameters.set(value.slot() - 1, switch (value.kind()) {
                case DRAWN_NUMBER -> String.valueOf(random.nextDouble());
                case DRAWN_UUID -> new java.util.UUID(random.nextLong() & 0xffff_ffff_ffff_0fffL | 0x4000L,
                        random.nextLong() & 0x3fff_ffff_ffff_ffffL | 0x8000_0000_0000_0000L).toString();
                case ACCEPTANCE_TIME, SEQUENCE_VALUE -> null;
                default -> value.value().orElse(null);
            });
        }
        return parameters;
    }

    /**
     * @return the slots the gateway decides rather than the session, by their index from 0: the drawn values and the
     *         acceptance time, which differ on a resend of the same transaction
     */
    public java.util.SortedMap<Integer, SlotKind> decided() {
        final java.util.SortedMap<Integer, SlotKind> decided = new java.util.TreeMap<>();
        this.values.stream().filter(value -> value.kind() == SlotKind.ACCEPTANCE_TIME
                || value.kind() == SlotKind.DRAWN_NUMBER || value.kind() == SlotKind.DRAWN_UUID)
                .forEach(value -> decided.put(value.slot() - 1, value.kind()));
        return decided;
    }

    /** @return the pinned values as a preview shows them, separated by commas; {@code null} when there are none */
    public String pinnedValues() {
        return this.values.isEmpty() ? null
                : this.values.stream().map(PinnedValue::text).collect(Collectors.joining(", "));
    }
}
