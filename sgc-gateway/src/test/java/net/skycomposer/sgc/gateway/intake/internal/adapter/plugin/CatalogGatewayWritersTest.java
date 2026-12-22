package net.skycomposer.sgc.gateway.intake.internal.adapter.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.StructureCatalog;
import net.skycomposer.sgc.gateway.ReferenceCatalogs;

// [utest -> dsn~exclusive-replicable-virtual-schemas~1]
class CatalogGatewayWritersTest {
    private static final RelationName TRANSFERS = RelationName.of("bank", "transfers");
    private final ReferenceCatalogs catalogs = mock(ReferenceCatalogs.class);
    private final StructureCatalog catalog = mock(StructureCatalog.class);
    private final ProviderSession session = mock(ProviderSession.class);
    private final CatalogGatewayWriters writers = new CatalogGatewayWriters(this.catalogs);

    @Test
    void asksTheReferencesCatalogAndClosesItsSession() throws Exception {
        when(this.catalogs.open("rewind-bank"))
                .thenReturn(Optional.of(new ReferenceCatalogs.CatalogSession(this.catalog, this.session)));
        when(this.catalog.writesThroughGateway(this.session, "teller", TRANSFERS, Set.of("INSERT"))).thenReturn(true);
        assertThat(this.writers.mayWrite("rewind-bank", "teller", TRANSFERS, Set.of("INSERT"))).contains(true);
        verify(this.session).close();
    }

    @Test
    void aReferenceWithoutACatalogLoginOrAFailedQuestionAnswersNothing() throws Exception {
        when(this.catalogs.open("rewind-bank")).thenReturn(Optional.empty());
        assertThat(this.writers.mayWrite("rewind-bank", "teller", TRANSFERS, Set.of("INSERT"))).isEmpty();
        when(this.catalogs.open("rewind-bank")).thenThrow(new ProviderException("08001", "no answer", null));
        assertThat(this.writers.mayWrite("rewind-bank", "teller", TRANSFERS, Set.of("INSERT"))).isEmpty();
    }
}
