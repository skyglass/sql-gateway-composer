package net.skycomposer.sgc.gateway.intake.internal.adapter.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import net.skycomposer.sgc.database.spi.CaptureReadiness;
import net.skycomposer.sgc.database.spi.CaptureReadiness.CaptureProblem;
import net.skycomposer.sgc.database.spi.CaptureReadiness.CaptureProblemKind;
import net.skycomposer.sgc.database.spi.DatabaseProvider;
import net.skycomposer.sgc.database.spi.ProviderEndpoint;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.StructureCatalog;
import net.skycomposer.sgc.database.spi.StructureCatalog.SchemaWriters;
import net.skycomposer.sgc.gateway.ReferenceCatalogs;
import net.skycomposer.sgc.gateway.ReferenceCatalogs.CatalogSession;
import net.skycomposer.sgc.gateway.Secret;
import net.skycomposer.sgc.gateway.intake.application.port.DatabaseProviderLoader;
import net.skycomposer.sgc.gateway.intake.application.port.ProviderEndpoints;
import net.skycomposer.sgc.gateway.intake.application.port.ReferenceDatabases;
import net.skycomposer.sgc.gateway.intake.domain.DatabaseInspection;
import net.skycomposer.sgc.gateway.intake.domain.ReferenceDatabase;

// [utest -> dsn~exclusive-replicable-virtual-schemas~1]
class CatalogDatabaseInspectorTest {
    private static final String REWIND_BANK = "rewind-bank";
    private final ReferenceDatabase rewindBank = new ReferenceDatabase(REWIND_BANK, "db", 5432, "bank", "postgresql");
    private final ReferenceCatalogs catalogs = mock(ReferenceCatalogs.class);
    private final ReferenceDatabases databases = mock(ReferenceDatabases.class);
    private final ProviderEndpoints endpoints = mock(ProviderEndpoints.class);
    private final DatabaseProviderLoader providers = mock(DatabaseProviderLoader.class);
    private final DatabaseProvider provider = mock(DatabaseProvider.class);
    private final CaptureReadiness readiness = mock(CaptureReadiness.class);
    private final StructureCatalog catalog = mock(StructureCatalog.class);
    private final ProviderSession session = mock(ProviderSession.class);
    private final MockEnvironment environment = new MockEnvironment()
            .withProperty("sgc.gateway.references.rewind-bank.catalog-user", "sgc_catalog")
            .withProperty("sgc.gateway.references.rewind-bank.catalog-password", "env:SGC_CATALOG_PASSWORD")
            .withProperty("sgc.gateway.references.rewind-bank.apply-user", "sgc_apply");
    private final CatalogDatabaseInspector inspector = new CatalogDatabaseInspector(this.catalogs, this.databases,
            this.endpoints, this.providers, reference -> Secret.of("catalog-secret"), this.environment);

    @BeforeEach
    void reference() throws ProviderException {
        when(this.catalogs.open(REWIND_BANK)).thenReturn(Optional.of(new CatalogSession(this.catalog, this.session)));
        when(this.databases.find(REWIND_BANK)).thenReturn(Optional.of(this.rewindBank));
        when(this.providers.provider("postgresql")).thenReturn(Optional.of(this.provider));
        when(this.provider.captureReadiness()).thenReturn(Optional.of(this.readiness));
        final ProviderEndpoint endpoint = mock(ProviderEndpoint.class);
        when(this.endpoints.endpoint(this.rewindBank)).thenReturn(endpoint);
    }

    @Test
    void listsTheDatabasesWithACatalogLogin() {
        when(this.catalogs.references()).thenReturn(List.of(REWIND_BANK));
        assertThat(this.inspector.databases()).containsExactly(REWIND_BANK);
    }

    @Test
    void inspectsTheSchemaItsWritersAndTheCaptureProblemsTheCatalogLoginCanSee() throws ProviderException {
        when(this.catalog.schemaExists(this.session, "bank")).thenReturn(true);
        when(this.catalog.writers(this.session, "bank", "dana", "sgc_apply"))
                .thenReturn(Optional.of(new SchemaWriters(true, 0, Set.of("teller"))));
        when(this.readiness.check(any(), any(), any())).thenReturn(List.of(
                new CaptureProblem(CaptureProblemKind.NO_RIGHT_TO_CAPTURE, "sgc_catalog", "E-PG-14: no right"),
                new CaptureProblem(CaptureProblemKind.PUBLICATION_MISSING, "bank", "E-PG-16: no publication")));
        assertThat(this.inspector.inspect(REWIND_BANK, "bank", "dana")).isEqualTo(new DatabaseInspection(REWIND_BANK,
                true, true, true, 0, Set.of("teller"), List.of("E-PG-16: no publication")));
    }

    @Test
    void aSchemaThatIsNotACaptureNameIsInspectedWithoutItsCapture() throws ProviderException {
        when(this.catalog.schemaExists(this.session, "Bank")).thenReturn(true);
        when(this.catalog.writers(this.session, "Bank", "dana", "sgc_apply"))
                .thenReturn(Optional.of(new SchemaWriters(true, 0, Set.of())));
        assertThat(this.inspector.inspect(REWIND_BANK, "Bank", "dana").captureProblems()).isEmpty();
    }

    @Test
    void aMissingSchemaAnUnknownReferenceAnUnreadableCatalogAndAFailureAreTheirOwnFindings()
            throws ProviderException {
        assertThat(this.inspector.inspect(REWIND_BANK, "gone", "dana")).isEqualTo(
                DatabaseInspection.withoutSchema(REWIND_BANK));
        when(this.catalogs.open("elsewhere")).thenReturn(Optional.empty());
        assertThat(this.inspector.inspect("elsewhere", "bank", "dana")).isEqualTo(
                DatabaseInspection.unanswered("elsewhere"));
        when(this.catalog.schemaExists(this.session, "bank")).thenReturn(true);
        when(this.catalog.writers(this.session, "bank", "dana", "sgc_apply")).thenReturn(Optional.empty());
        assertThat(this.inspector.inspect(REWIND_BANK, "bank", "dana").answered()).isFalse();
        when(this.catalogs.open("down")).thenThrow(new ProviderException("08001", "down", null));
        assertThat(this.inspector.inspect("down", "bank", "dana").answered()).isFalse();
    }

    @Test
    void aDatabaseWithoutCaptureReadinessHasNoCaptureProblems() throws ProviderException {
        when(this.provider.captureReadiness()).thenReturn(Optional.empty());
        when(this.catalog.schemaExists(this.session, "bank")).thenReturn(true);
        when(this.catalog.writers(this.session, "bank", "dana", "sgc_apply"))
                .thenReturn(Optional.of(new SchemaWriters(true, 0, Set.of())));
        assertThat(this.inspector.inspect(REWIND_BANK, "bank", "dana").captureProblems()).isEmpty();
    }
}
