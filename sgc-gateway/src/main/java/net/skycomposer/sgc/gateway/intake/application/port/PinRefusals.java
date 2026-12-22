package net.skycomposer.sgc.gateway.intake.application.port;

import org.jmolecules.architecture.hexagonal.Port;

/**
 * Records a write into an exclusive replicable virtual schema that intake refused (ADR-214): logged with its rule and
 * the gateway's version, and counted as {@code sgc.intake.refused{check=<rule>}}; nothing is stored, because a refused
 * write commits nothing.
 */
@Port
public interface PinRefusals {
    /**
     * @param rule      the rule that refused it, its error code
     * @param reference the reference the write went to
     */
    void refused(String rule, String reference);
}
