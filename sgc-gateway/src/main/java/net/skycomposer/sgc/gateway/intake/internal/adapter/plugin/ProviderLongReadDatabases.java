package net.skycomposer.sgc.gateway.intake.internal.adapter.plugin;

import java.util.Optional;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.database.spi.DatabasePassword;
import net.skycomposer.sgc.database.spi.DatabaseProvider;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.ResultTables;
import net.skycomposer.sgc.gateway.SecretReference;
import net.skycomposer.sgc.gateway.SecretStore;
import net.skycomposer.sgc.gateway.intake.application.port.DatabaseProviderLoader;
import net.skycomposer.sgc.gateway.intake.application.port.LongReadDatabases;
import net.skycomposer.sgc.gateway.intake.application.port.ProviderEndpoints;
import net.skycomposer.sgc.gateway.intake.application.port.ReferenceDatabases;
import net.skycomposer.sgc.gateway.intake.domain.ReferenceDatabase;

/**
 * The reference databases of long reads through their plugins (ADR-144): a read runs on a session of the client's own
 * login, and an ended read's result table is dropped with the reference's apply login,
 * {@code sgc.gateway.references.<name>.apply-user}, which owns the schema of the results.
 */
@SecondaryAdapter
@Component
class ProviderLongReadDatabases implements LongReadDatabases {
    private final ReferenceDatabases databases;
    private final ProviderEndpoints endpoints;
    private final DatabaseProviderLoader providers;
    private final SecretStore secrets;
    private final Environment environment;

    ProviderLongReadDatabases(final ReferenceDatabases databases, final ProviderEndpoints endpoints,
            final DatabaseProviderLoader providers, final SecretStore secrets, final Environment environment) {
        this.databases = databases;
        this.endpoints = endpoints;
        this.providers = providers;
        this.secrets = secrets;
        this.environment = environment;
    }

    @Override
    public Optional<ResultTables> tables(final String reference) {
        return provider(reference).flatMap(DatabaseProvider::resultTables);
    }

    @Override
    public ProviderSession open(final String reference, final LoginCredentials login) throws ProviderException {
        final ReferenceDatabase database = this.databases.find(reference).orElseThrow(
                () -> new ProviderException("08006", "The reference " + reference + " is not configured.", null));
        return provider(reference).orElseThrow().open(this.endpoints.endpoint(database), login);
    }

    // [impl -> dsn~asynchronous-queries-with-expiring-results~1]
    @Override
    public boolean drop(final String reference, final String schema, final String table) throws ProviderException {
        final String prefix = "sgc.gateway.references." + reference + ".";
        final String user = this.environment.getProperty(prefix + "apply-user");
        final String password = this.environment.getProperty(prefix + "apply-password");
        final Optional<ResultTables> tables = tables(reference);
        final Optional<ReferenceDatabase> database = this.databases.find(reference);
        if (user == null || password == null || tables.isEmpty() || database.isEmpty()) {
            return false;
        }
        final DatabasePassword secret = this.secrets.read(SecretReference.parse(password)).use(DatabasePassword::of);
        try (ProviderSession session = provider(reference).orElseThrow().open(this.endpoints.endpoint(database.get()),
                new LoginCredentials.Password(user, secret))) {
            session.execute(tables.get().drop(schema, table));
        }
        return true;
    }

    private Optional<DatabaseProvider> provider(final String reference) {
        return this.databases.find(reference).flatMap(database -> this.providers.provider(database.provider()));
    }
}
