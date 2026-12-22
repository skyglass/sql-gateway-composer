package net.skycomposer.sgc.gateway.intake.internal.adapter.micrometer;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Objects;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.gateway.intake.application.port.PinRefusals;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Logs each refused write into an exclusive replicable virtual schema with its rule and the gateway's version, and
 * counts it as {@code sgc.intake.refused{check=<rule>}}, beside the refusals of the intake checks.
 */
@SecondaryAdapter
@Component
class MicrometerPinRefusals implements PinRefusals {
    static final String NAME = "sgc.intake.refused";
    private static final Logger LOG = System.getLogger(MicrometerPinRefusals.class.getName());

    private final MeterRegistry registry;
    private final String version;

    @Autowired
    MicrometerPinRefusals(final MeterRegistry registry) {
        this(registry, Objects.requireNonNullElse(MicrometerPinRefusals.class.getPackage().getImplementationVersion(),
                "development"));
    }

    MicrometerPinRefusals(final MeterRegistry registry, final String version) {
        this.registry = registry;
        this.version = version;
    }

    // [impl -> dsn~provider-rewrites-writes-into-typed-slots~1]
    @Override
    public void refused(final String rule, final String reference) {
        this.registry.counter(NAME, "check", rule).increment();
        LOG.log(Level.INFO, "A write into an exclusive replicable virtual schema on reference {0} was refused by the "
                + "rule {1} of gateway version {2}.", reference, rule, this.version);
    }
}
