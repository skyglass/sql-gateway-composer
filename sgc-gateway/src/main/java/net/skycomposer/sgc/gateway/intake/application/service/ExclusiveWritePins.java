package net.skycomposer.sgc.gateway.intake.application.service;

import net.skycomposer.sgc.gateway.intake.domain.Refusal;
import java.util.Map;
import java.util.Optional;

import net.skycomposer.sgc.database.spi.SessionSettings;
import net.skycomposer.sgc.database.spi.StatementAnalysis;
import net.skycomposer.sgc.gateway.intake.application.port.GatewayWriters;
import net.skycomposer.sgc.gateway.intake.application.port.PinRefusals;
import net.skycomposer.sgc.gateway.intake.application.port.StatementGrammar;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.PinDecision;
import net.skycomposer.sgc.gateway.intake.domain.ReplicatedWritePinnerDomainService;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;

/**
 * Pins a write into an exclusive replicable virtual schema for the use cases that take one (ADR-214): the provider's
 * rewrite, the domain's rules, the reference's answer on who may write, and the record of a refusal.
 */
final class ExclusiveWritePins {
    private final StatementGrammar grammar;
    private final GatewayWriters writers;
    private final PinRefusals refusals;
    private final ReplicatedWritePinnerDomainService rules = new ReplicatedWritePinnerDomainService();

    ExclusiveWritePins(final StatementGrammar grammar, final GatewayWriters writers, final PinRefusals refusals) {
        this.grammar = grammar;
        this.writers = writers;
        this.refusals = refusals;
    }

    /**
     * @param configured the configurations of the schemas a write names
     * @return the first exclusive replicable virtual schema among them, by name
     */
    static Optional<String> exclusiveSchema(final Map<String, SchemaConfiguration> configured) {
        return configured.values().stream().filter(found -> found.mode() == SchemaMode.EXCLUSIVE_REPLICABLE)
                .map(SchemaConfiguration::schema).sorted().findFirst();
    }

    /**
     * @param schema  the exclusive replicable virtual schema a structure change names
     * @param session the session that sends it
     * @param login   the client's own login
     * @return the refusal of a structure change the login may not send, which is logged and counted; empty when it may
     */
    Optional<Refusal> structureChange(final String schema, final ClientSession session, final String login) {
        final Optional<PinDecision.Refused> refused = this.rules.structureChangeAuthorized(
                this.writers.mayChangeStructure(session.reference(), login, schema), login, schema);
        refused.ifPresent(refusal -> this.refusals.refused(refusal.rule(), session.reference()));
        return refused.map(PinDecision.Refused::refusal);
    }

    /**
     * @param sql      the write, without the gateway's preview marker
     * @param analysis its analysis
     * @param schema   the exclusive replicable virtual schema it writes
     * @param session  the session that sends it
     * @param login    the client's own login
     * @param settings the session's settings
     * @return the pinned write, or its refusal, which is logged and counted
     */
    PinDecision decide(final String sql, final StatementAnalysis analysis, final String schema,
            final ClientSession session, final String login, final SessionSettings settings) {
        PinDecision decision = this.rules.decide(this.grammar.pin(sql), analysis, schema, session.schema(), login,
                settings);
        if (decision instanceof final PinDecision.Pinned pinned) {
            decision = this.rules.authorized(pinned, this.writers.mayWrite(session.reference(), login,
                    pinned.write().target(), pinned.write().privileges()), login);
        }
        if (decision instanceof final PinDecision.Refused refused) {
            this.refusals.refused(refused.rule(), session.reference());
        }
        return decision;
    }
}
