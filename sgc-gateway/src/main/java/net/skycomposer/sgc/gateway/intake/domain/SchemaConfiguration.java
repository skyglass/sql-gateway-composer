package net.skycomposer.sgc.gateway.intake.domain;

import java.util.Objects;
import java.util.Optional;

import org.jmolecules.ddd.annotation.ValueObject;

/**
 * How the gateway treats one schema: its mode and the reference database it lives on.
 *
 * @param schema    the schema's name, as PostgreSQL folds it
 * @param mode      how the gateway treats it
 * @param reference   the name of its reference database
 * @param logIdentity the identity of the transaction log of an exclusive replicable virtual schema's declaration;
 *                    empty for every other mode
 */
@ValueObject
public record SchemaConfiguration(String schema, SchemaMode mode, String reference, Optional<String> logIdentity) {

    /** Refuses a configuration without a schema, mode, or reference. */
    public SchemaConfiguration {
        Objects.requireNonNull(schema, "schema");
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(reference, "reference");
        Objects.requireNonNull(logIdentity, "logIdentity");
    }

    /**
     * @param schema    the schema's name, as PostgreSQL folds it
     * @param mode      how the gateway treats it
     * @param reference the name of its reference database
     */
    public SchemaConfiguration(final String schema, final SchemaMode mode, final String reference) {
        this(schema, mode, reference, Optional.empty());
    }
}
