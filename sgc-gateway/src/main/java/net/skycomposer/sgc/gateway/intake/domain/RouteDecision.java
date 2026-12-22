package net.skycomposer.sgc.gateway.intake.domain;

import java.util.Optional;

import org.jmolecules.ddd.annotation.ValueObject;

/**
 * The route the statement router decided for one statement (ADR-177).
 *
 * @param route     where the statement goes
 * @param reference the reference database it goes to, empty when it is refused before one is known
 * @param refusal   why it is refused, with its error code and mitigation; empty when it may take its route
 */
@ValueObject
public record RouteDecision(Route route, Optional<String> reference, Optional<String> refusal) {

    static RouteDecision passThrough(final String reference) {
        return new RouteDecision(Route.PASS_THROUGH, Optional.of(reference), Optional.empty());
    }

    static RouteDecision replicate(final String reference) {
        return new RouteDecision(Route.REPLICATE, Optional.of(reference), Optional.empty());
    }

    static RouteDecision buffer(final String reference) {
        return new RouteDecision(Route.BUFFER, Optional.of(reference), Optional.empty());
    }

    static RouteDecision refused(final Route route, final Optional<String> reference, final String refusal) {
        return new RouteDecision(route, reference, Optional.of(refusal));
    }

    /** @return whether the statement must be refused */
    public boolean isRefused() {
        return this.refusal.isPresent();
    }
}
