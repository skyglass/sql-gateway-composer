package net.skycomposer.sgc.database.spi;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * A provider's rewrite of one write, so that every database applies the same values (ADR-214): the write with a slot
 * {@code $n} in place of each value that would differ per database, the table it writes with the privileges it needs,
 * or the refusal of what cannot be kept the same.
 *
 * @param rewritten  the write with its slots; empty when it is refused
 * @param slots      the slots in the order of their numbers
 * @param target     the table it writes; empty when it is refused
 * @param privileges the privileges it needs on the table, such as {@code INSERT}
 * @param refusal    why it cannot be kept the same; empty when it is pinned
 */
public record WritePinning(String rewritten, List<Slot> slots, Optional<RelationName> target, Set<String> privileges,
        Optional<Refusal> refusal) {

    /** Copies the slots and the privileges. */
    public WritePinning {
        Objects.requireNonNull(rewritten, "rewritten must not be null");
        Objects.requireNonNull(target, "target must not be null");
        Objects.requireNonNull(refusal, "refusal must not be null");
        slots = List.copyOf(slots);
        privileges = Set.copyOf(privileges);
    }

    /**
     * One slot of a pinned write.
     *
     * @param number   its number, as {@code $n} names it in the rewritten write
     * @param kind     what fills it
     * @param replaces the text of the functions it replaces, as the client wrote them, separated by commas
     */
    public record Slot(int number, SlotKind kind, String replaces) {
        /** Validates the slot. */
        public Slot {
            Objects.requireNonNull(kind, "kind must not be null");
            Objects.requireNonNull(replaces, "replaces must not be null");
        }
    }

    /**
     * Why a write cannot be kept the same on every database.
     *
     * @param rule     the rule that refuses it, its error code, such as {@code E-PG-18}
     * @param sqlState the SQLSTATE the client gets
     * @param message  the message with its error code and mitigation
     */
    public record Refusal(String rule, String sqlState, String message) {
        /** Validates the refusal. */
        public Refusal {
            Objects.requireNonNull(rule, "rule must not be null");
            Objects.requireNonNull(sqlState, "sqlState must not be null");
            Objects.requireNonNull(message, "message must not be null");
        }
    }

    /**
     * @param rewritten  the write with its slots
     * @param slots      the slots in the order of their numbers
     * @param target     the table it writes
     * @param privileges the privileges it needs on the table
     * @return the pinned write
     */
    public static WritePinning pinned(final String rewritten, final List<Slot> slots, final RelationName target,
            final Set<String> privileges) {
        return new WritePinning(rewritten, slots, Optional.of(target), privileges, Optional.empty());
    }

    /**
     * @param refusal why the write cannot be kept the same
     * @return the refused write
     */
    public static WritePinning refused(final Refusal refusal) {
        return new WritePinning("", List.of(), Optional.empty(), Set.of(), Optional.of(refusal));
    }
}
