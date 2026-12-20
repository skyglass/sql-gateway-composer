package net.skycomposer.sgc.gateway.intake.internal.adapter.plugin;

import java.util.List;
import java.util.Optional;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.database.spi.CaptureReadiness;
import net.skycomposer.sgc.database.spi.DatabasePassword;
import net.skycomposer.sgc.database.spi.DatabaseProvider;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.NativeTransactionLogReader;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.StructureCatalog;
import net.skycomposer.sgc.gateway.ReferenceCatalogs;
import net.skycomposer.sgc.gateway.SecretStore;
import net.skycomposer.sgc.gateway.intake.application.port.DatabaseInspector;
import net.skycomposer.sgc.gateway.intake.application.port.DatabaseProviderLoader;
import net.skycomposer.sgc.gateway.intake.application.port.ProviderEndpoints;
import net.skycomposer.sgc.gateway.intake.application.port.ReferenceDatabases;
import net.skycomposer.sgc.gateway.intake.domain.DatabaseInspection;
import net.skycomposer.sgc.gateway.intake.domain.ReferenceDatabase;

/**
 * Inspects a schema through the catalog login of each reference (ADR-206): whether it exists, whether the declarer is a
 * member of its owner role, how many relations it holds, which logins besides the reference's apply login may write it,
 * and what keeps its change capture from working, as far as the catalog login can tell (ADR-154, ADR-212).
 */
@SecondaryAdapter
@Component
class CatalogDatabaseInspector implements DatabaseInspector {
    private final ReferenceCatalogs catalogs;
    private final ReferenceDatabases databases;
    private final ProviderEndpoints endpoints;
    private final DatabaseProviderLoader providers;
    private final SecretStore secrets;
    private final Environment environment;

    CatalogDatabaseInspector(final ReferenceCatalogs catalogs, final ReferenceDatabases databases,
            final ProviderEndpoints endpoints, final DatabaseProviderLoader providers, final SecretStore secrets,
            final Environment environment) {
        this.catalogs = catalogs;
        this.databases = databases;
        this.endpoints = endpoints;
        this.providers = providers;
        this.secrets = secrets;
        this.environment = environment;
    }

    @Override
    public List<String> databases() {
        return this.catalogs.references();
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public DatabaseInspection inspect(final String database, final String schema, final String declarer) {
        try {
            final Optional<ReferenceCatalogs.CatalogSession> opened = this.catalogs.open(database);
            if (opened.isEmpty()) {
                return DatabaseInspection.unanswered(database);
            }
            final StructureCatalog catalog = opened.get().catalog();
            try (ProviderSession session = opened.get().session()) {
                if (!catalog.schemaExists(session, schema)) {
                    return DatabaseInspection.withoutSchema(database);
                }
                final String applyUser = this.environment.getProperty(
                        "sgc.gateway.references." + database + ".apply-user", "");
                final Optional<StructureCatalog.SchemaWriters> writers = catalog.writers(session, schema, declarer,
                        applyUser);
                if (writers.isEmpty()) {
                    return DatabaseInspection.unanswered(database);
                }
                return new DatabaseInspection(database, true, true, writers.get().declarerMayDeclare(),
                        writers.get().relations(), writers.get().otherWriters(), captureProblems(database, schema));
            }
        } catch (final ProviderException exception) {
            return DatabaseInspection.unanswered(database);
        }
    }

    /**
     * @return the problems of the schema's change capture the catalog login can see; whether the capture login may read
     *         the database's log is the capture login's own check
     */
    private List<String> captureProblems(final String database, final String schema) throws ProviderException {
        final Optional<ReferenceDatabase> reference = this.databases.find(database);
        final Optional<ProviderReferenceCatalogs.CatalogLogin> login = ProviderReferenceCatalogs.CatalogLogin
                .of(this.environment, database);
        final Optional<CaptureReadiness> readiness = reference
                .flatMap(found -> this.providers.provider(found.provider()))
                .flatMap(DatabaseProvider::captureReadiness);
        final NativeTransactionLogReader.Capture capture;
        try {
            capture = new NativeTransactionLogReader.Capture(schema, schema);
        } catch (final IllegalArgumentException exception) {
            return List.of();
        }
        if (reference.isEmpty() || login.isEmpty() || readiness.isEmpty()) {
            return List.of();
        }
        final DatabasePassword password = this.secrets.read(login.get().catalogPassword()).use(DatabasePassword::of);
        return readiness.get().check(this.endpoints.endpoint(reference.get()),
                new LoginCredentials.Password(login.get().catalogUser(), password), capture).stream()
                .filter(problem -> problem.kind() != CaptureReadiness.CaptureProblemKind.NO_RIGHT_TO_CAPTURE)
                .map(CaptureReadiness.CaptureProblem::message).toList();
    }
}
