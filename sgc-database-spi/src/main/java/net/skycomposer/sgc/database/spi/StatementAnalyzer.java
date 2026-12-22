package net.skycomposer.sgc.database.spi;

import java.util.Optional;

/**
 * The analysis of one database's statements with the plugin's own grammar, which the gateway finds by its name with
 * {@link java.util.ServiceLoader} (ADR-178). A statement outside the grammar is {@link StatementKind#UNRECOGNIZED},
 * never an error, so the analysis is conservative by construction.
 */
public interface StatementAnalyzer {
    /** @return the plugin's name, as the gateway chooses it with {@code sgc.gateway.database}, such as {@code postgresql} */
    String name();

    /**
     * Analyzes the statements of one request.
     *
     * @param sql one statement, or several separated by semicolons
     * @return their kind and every relation they name
     */
    StatementAnalysis analyze(String sql);

    /**
     * Analyzes the statements of one request, and refuses them before parsing when they are nested deeper than the
     * limit (ADR-207). A grammar without such a scan analyzes them as {@link #analyze(String)} does.
     *
     * @param sql      one statement, or several separated by semicolons
     * @param maxDepth the deepest nesting of brackets and {@code CASE} expressions it parses
     * @return their kind and every relation they name
     * @throws StatementTooComplexException when they are nested deeper than the limit
     */
    default StatementAnalysis analyze(final String sql, final int maxDepth) {
        return analyze(sql);
    }

    /**
     * Rewrites one write so that every database applies the same values (ADR-214): each value that would differ per
     * database becomes a slot, and what cannot be kept the same is refused.
     *
     * @param sql one write, without the gateway's leading marker
     * @return its rewrite or its refusal; empty when the grammar cannot pin writes, or the statement is no single write
     */
    default Optional<WritePinning> pin(final String sql) {
        return Optional.empty();
    }
}
