package net.skycomposer.sgc.gateway.intake.domain;

import java.util.Objects;
import java.util.Optional;

import org.jmolecules.ddd.annotation.ValueObject;

import net.skycomposer.sgc.database.spi.SlotKind;

/**
 * A value of a write that would differ per database, decided once and kept in a slot of the rewritten write (ADR-214).
 *
 * @param slot     its slot's number, {@code $n}
 * @param kind     what fills it
 * @param replaces the functions it replaces, as the client wrote them
 * @param value    the session's value it takes, known at intake; empty for a value the transaction log decides
 */
@ValueObject
public record PinnedValue(int slot, SlotKind kind, String replaces, Optional<String> value) {

    /** Validates the value. */
    public PinnedValue {
        Objects.requireNonNull(kind, "kind must not be null");
        Objects.requireNonNull(replaces, "replaces must not be null");
        Objects.requireNonNull(value, "value must not be null");
    }

    /** @return the value as a preview shows it, such as {@code $2 current_user = teller} */
    public String text() {
        return "$" + this.slot + " " + this.replaces + this.value.map(known -> " = " + known).orElse("");
    }
}
