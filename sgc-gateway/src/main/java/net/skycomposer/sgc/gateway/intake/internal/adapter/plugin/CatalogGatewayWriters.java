package net.skycomposer.sgc.gateway.intake.internal.adapter.plugin;

import java.util.Optional;
import java.util.Set;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.gateway.ReferenceCatalogs;
import net.skycomposer.sgc.gateway.intake.application.port.GatewayWriters;

/** Asks the reference's catalog login who may write a table through the gateway (ADR-154, ADR-206). */
@SecondaryAdapter
@Component
class CatalogGatewayWriters implements GatewayWriters {
    private final ReferenceCatalogs catalogs;

    CatalogGatewayWriters(final ReferenceCatalogs catalogs) {
        this.catalogs = catalogs;
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public Optional<Boolean> mayChangeStructure(final String reference, final String login, final String schema) {
        try {
            final Optional<ReferenceCatalogs.CatalogSession> opened = this.catalogs.open(reference);
            if (opened.isEmpty()) {
                return Optional.empty();
            }
            try (ProviderSession session = opened.get().session()) {
                return Optional.of(opened.get().catalog().changesStructureThroughGateway(session, login, schema));
            }
        } catch (final ProviderException _) {
            return Optional.empty();
        }
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public Optional<Boolean> mayWrite(final String reference, final String login, final RelationName table,
            final Set<String> privileges) {
        try {
            final Optional<ReferenceCatalogs.CatalogSession> opened = this.catalogs.open(reference);
            if (opened.isEmpty()) {
                return Optional.empty();
            }
            try (ProviderSession session = opened.get().session()) {
                return Optional.of(opened.get().catalog().writesThroughGateway(session, login, table, privileges));
            }
        } catch (final ProviderException _) {
            return Optional.empty();
        }
    }
}
