package net.skycomposer.sgc.gateway.intake.domain;

import java.time.Instant;
import java.util.Objects;

import org.jmolecules.ddd.annotation.ValueObject;

/**
 * A schema's declaration: how the gateway treats it, who declared it, and when (ADR-173).
 *
 * @param configuration how the gateway treats the schema
 * @param declaredBy    the role that declared it
 * @param declaredAt    when it was declared
 * @param databases     the state of each database of an exclusive replicable virtual schema, in its order; empty for
 *                      every other mode
 */
@ValueObject
public record SchemaDeclaration(SchemaConfiguration configuration, String declaredBy, Instant declaredAt,
        java.util.Map<String, DatabaseState> databases) {
    /** Refuses a declaration without its configuration, role, or time. */
    public SchemaDeclaration {
        Objects.requireNonNull(configuration, "configuration");
        Objects.requireNonNull(declaredBy, "declaredBy");
        Objects.requireNonNull(declaredAt, "declaredAt");
        databases = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(databases));
    }

    /**
     * @param configuration how the gateway treats the schema
     * @param declaredBy    who declared it
     * @param declaredAt    when
     */
    public SchemaDeclaration(final SchemaConfiguration configuration, final String declaredBy, final Instant declaredAt) {
        this(configuration, declaredBy, declaredAt, java.util.Map.of());
    }
}
