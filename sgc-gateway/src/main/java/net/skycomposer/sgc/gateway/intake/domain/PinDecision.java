package net.skycomposer.sgc.gateway.intake.domain;

import java.util.Objects;

import org.jmolecules.ddd.annotation.ValueObject;

/** What intake decided on a write into an exclusive replicable virtual schema (ADR-214). */
public sealed interface PinDecision {

    /**
     * The write is pinned and may be written.
     *
     * @param write the pinned write
     */
    @ValueObject
    record Pinned(PinnedWrite write) implements PinDecision {
        /** Validates the decision. */
        public Pinned {
            Objects.requireNonNull(write, "write must not be null");
        }
    }

    /**
     * The write is refused, and nothing is kept.
     *
     * @param rule    the rule that refused it, its error code
     * @param refusal the refusal the client gets
     */
    @ValueObject
    record Refused(String rule, Refusal refusal) implements PinDecision {
        /** Validates the decision. */
        public Refused {
            Objects.requireNonNull(rule, "rule must not be null");
            Objects.requireNonNull(refusal, "refusal must not be null");
        }
    }
}
