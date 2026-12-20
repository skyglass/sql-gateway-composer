package net.skycomposer.sgc.gateway.intake.domain;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.jmolecules.ddd.annotation.ValueObject;

/**
 * The outcome of {@code CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA}: the schema declared with each database's state,
 * or the refusal of the first unfit database (ADR-154).
 */
public sealed interface ExclusiveDeclaration {

    /**
     * The schema is declared.
     *
     * @param schema   the schema
     * @param states   each database's state, in the statement's order
     * @param warnings the warnings of the databases' change capture
     */
    @ValueObject
    record Declared(String schema, Map<String, DatabaseState> states, List<String> warnings)
            implements ExclusiveDeclaration {
        /** Validates the declaration and keeps the order of its databases. */
        public Declared {
            Objects.requireNonNull(schema, "schema");
            states = Collections.unmodifiableMap(new LinkedHashMap<>(states));
            warnings = List.copyOf(warnings);
        }
    }

    /**
     * The schema is not declared.
     *
     * @param refusal the refusal
     */
    @ValueObject
    record Refused(Refusal refusal) implements ExclusiveDeclaration {
        /** Validates the refusal. */
        public Refused {
            Objects.requireNonNull(refusal, "refusal");
        }
    }
}
