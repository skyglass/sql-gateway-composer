package net.skycomposer.sgc.gateway.intake.application.service;

import java.util.Optional;
import java.util.OptionalLong;

import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.gateway.intake.domain.ReadFloor;

/**
 * Routes a session's reads of an exclusive replicable virtual schema to one of its databases (ADR-84); a session reaches
 * the read routing through it, so that only an inbound adapter runs the use case (ADR-19).
 */
public interface ReadRouter {
    /**
     * @param sql           the statement
     * @param sessionSchema the session's schema
     * @param repeatable    whether the gateway can open the session's login again
     * @return the routed read; empty when the statement is not a read of one exclusive replicable virtual schema
     */
    Optional<StatementRouterUseCase.Plan> plan(String sql, String sessionSchema, boolean repeatable);

    /**
     * @param plan         the routed read
     * @param sessionFloor the session's read floor
     * @param acceptedLag  the most transactions the session accepts to lag behind the log's head; empty for any lag
     * @param role         the session's role
     * @param afterWrite   whether the session wrote since its last routed read
     * @param reader       runs the read on a database
     * @return the answer and its read boundary
     * @throws ProviderException when the reference refuses the read, or no database admits it within the wait
     */
    StatementRouterUseCase.Answer read(StatementRouterUseCase.Plan plan, ReadFloor sessionFloor,
            OptionalLong acceptedLag, String role, boolean afterWrite, StatementRouterUseCase.Reader reader)
            throws ProviderException;
}
