package net.skycomposer.sgc.gateway.intake.internal.adapter.plugin;

import java.util.List;

import org.jmolecules.architecture.hexagonal.PrimaryAdapter;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.gateway.intake.application.service.ExclusiveSchemaDeclarerUseCase;

/**
 * Turns readiness down while a database of an exclusive replicable virtual schema is deviating or unreachable, and names
 * each one with the reason (ADR-154): the gateway is then no longer the only writer of the schema there.
 */
@PrimaryAdapter
@Component("exclusiveSchemasHealthIndicator")
class ExclusiveSchemasHealthIndicator implements HealthIndicator {
    private final ExclusiveSchemaDeclarerUseCase declarer;

    ExclusiveSchemasHealthIndicator(final ExclusiveSchemaDeclarerUseCase declarer) {
        this.declarer = declarer;
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public Health health() {
        final List<String> problems = this.declarer.checkReadiness();
        return problems.isEmpty() ? Health.up().build() : Health.down().withDetail("databases", problems).build();
    }
}
