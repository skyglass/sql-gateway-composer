package net.skycomposer.sgc.database.spi;

import java.util.List;
import java.util.Optional;

/**
 * The gateway's decisions on the statements of one client session, which keep what its open transaction holds: its
 * write mode and its asynchronous writes until it ends (ADR-149, ADR-150). One instance serves one session, on the
 * thread that reads its requests.
 */
public interface ClientStatements {
    /**
     * @param statement  the statement, as it arrives or, when the gateway deferred it, as it runs
     * @param searchPath the session's search path, where an unqualified name is found
     * @param role       the role the session's statements run as
     * @return the gateway's answer: a refusal with its SQLSTATE and error code, {@link GatewayAnswer.Deferred} for a
     *         statement it answers when it runs, its answer when it runs; empty when it passes through
     */
    Optional<GatewayAnswer> decide(ClientStatement statement, SessionSearchPath searchPath, SessionRole role);

    /**
     * Decides a statement with the session's settings, which a write into an exclusive replicable virtual schema keeps
     * (ADR-214).
     *
     * @param statement  the statement, as it arrives or, when the gateway deferred it, as it runs
     * @param searchPath the session's search path, where an unqualified name is found
     * @param role       the role the session's statements run as
     * @param settings   the session's settings, such as PostgreSQL's {@code TimeZone}
     * @return the gateway's answer, as {@link #decide(ClientStatement, SessionSearchPath, SessionRole)} gives it
     */
    default Optional<GatewayAnswer> decide(final ClientStatement statement, final SessionSearchPath searchPath,
            final SessionRole role, final SessionSettings settings) {
        return decide(statement, searchPath, role);
    }

    /**
     * The warnings the gateway has for the session's client since it last asked, each given once, such as a dead
     * letter of a transaction the session wrote asynchronously; the protocol sends them as notices with the answer of
     * the session's next statement. It may be called from the thread that relays the database's answers.
     *
     * @return the warnings, with their warning codes; empty when there are none
     */
    default List<String> notices() {
        return List.of();
    }
}
