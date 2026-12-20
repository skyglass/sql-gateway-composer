package net.skycomposer.sgc.gateway.intake.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

import org.jmolecules.ddd.annotation.ValueObject;

/**
 * A schema declaration as {@code SHOW GATEWAY SCHEMAS} shows it to one client (ADR-173).
 *
 * @param configuration how the gateway treats the schema
 * @param declaredBy    the role that declared it, only when that is the client's role
 * @param declaredAt    when it was declared
 * @param databases     the state of each database of an exclusive replicable virtual schema, in its order; empty for
 *                      every other mode
 */
@ValueObject
public record ListedSchema(SchemaConfiguration configuration, Optional<String> declaredBy, Instant declaredAt,
        java.util.Map<String, DatabaseState> databases) {
    /** Refuses a listed schema without its configuration or time. */
    public ListedSchema {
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
    public ListedSchema(final SchemaConfiguration configuration, final Optional<String> declaredBy, final Instant declaredAt) {
        this(configuration, declaredBy, declaredAt, java.util.Map.of());
    }
}
