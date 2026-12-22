package net.skycomposer.sgc.gateway.intake.application.port;

import java.util.Optional;

import org.jmolecules.architecture.hexagonal.Port;

import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.database.spi.WritePinning;

/**
 * The grammar of the reference database, which analyzes a statement (ADR-178).
 */
@Port
public interface StatementGrammar {
    /**
     * @param sql one statement, or several separated by semicolons
     * @return its kind and the relations it names
     * @throws net.skycomposer.sgc.database.spi.StatementTooComplexException when it is nested deeper than the limit
     *                                                                          of {@code sgc.gateway.intake.max-expression-depth}
     */
    StatementAnalysis analyze(String sql);

    /**
     * @param sql one write
     * @return its rewrite into slots or its refusal (ADR-214); empty when the grammar cannot pin it
     */
    default Optional<WritePinning> pin(final String sql) {
        return Optional.empty();
    }
}
