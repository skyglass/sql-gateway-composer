package net.skycomposer.sgc.gateway.intake.internal.adapter.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;

import net.skycomposer.sgc.database.spi.DatabasePassword;
import net.skycomposer.sgc.database.spi.DatabaseProvider;
import net.skycomposer.sgc.database.spi.LoginCredentials;
import net.skycomposer.sgc.database.spi.ProviderEndpoint;
import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.ResultTables;
import net.skycomposer.sgc.gateway.Secret;
import net.skycomposer.sgc.gateway.SecretStore;
import net.skycomposer.sgc.gateway.intake.application.port.DatabaseProviderLoader;
import net.skycomposer.sgc.gateway.intake.application.port.ProviderEndpoints;
import net.skycomposer.sgc.gateway.intake.application.port.ReferenceDatabases;
import net.skycomposer.sgc.gateway.intake.domain.ReferenceDatabase;

class ProviderLongReadDatabasesTest {
    private static final ReferenceDatabase BANK = new ReferenceDatabase("rewind-bank", "db", 5432, "bank", "postgresql");

    private final ReferenceDatabases references = mock(ReferenceDatabases.class);
    private final ProviderEndpoints endpoints = mock(ProviderEndpoints.class);
    private final DatabaseProviderLoader providers = mock(DatabaseProviderLoader.class);
    private final SecretStore secrets = mock(SecretStore.class);
    private final DatabaseProvider provider = mock(DatabaseProvider.class);
    private final ResultTables tables = mock(ResultTables.class);
    private final ProviderSession session = mock(ProviderSession.class);
    private final MockEnvironment environment = new MockEnvironment();
    private final ProviderLongReadDatabases databases = new ProviderLongReadDatabases(this.references, this.endpoints,
            this.providers, this.secrets, this.environment);

    private void aReferenceThatKeepsResults() throws ProviderException {
        when(this.references.find("rewind-bank")).thenReturn(Optional.of(BANK));
        when(this.providers.provider("postgresql")).thenReturn(Optional.of(this.provider));
        when(this.provider.resultTables()).thenReturn(Optional.of(this.tables));
        final ProviderEndpoint endpoint = mock(ProviderEndpoint.class);
        when(this.endpoints.endpoint(BANK)).thenReturn(endpoint);
        when(this.provider.open(any(), any())).thenReturn(this.session);
        when(this.tables.drop("sgc_results", "q_1")).thenReturn("DROP TABLE q_1");
    }

    @Test
    void opensTheClientsOwnLoginAndRefusesAnUnknownReference() throws ProviderException {
        aReferenceThatKeepsResults();
        final LoginCredentials analyst = new LoginCredentials.Password("analyst",
                DatabasePassword.of("analyst-secret".toCharArray()));
        assertThat(this.databases.open("rewind-bank", analyst)).isSameAs(this.session);
        verify(this.provider).open(any(), org.mockito.ArgumentMatchers.same(analyst));
        assertThat(this.databases.tables("rewind-bank")).contains(this.tables);
        assertThat(this.databases.tables("unknown")).isEmpty();
        assertThat(catchThrowableOfType(ProviderException.class, () -> this.databases.open("unknown", analyst))
                .sqlState()).isEqualTo("08006");
    }

    // [utest -> dsn~asynchronous-queries-with-expiring-results~1]
    @Test
    void dropsAResultWithTheApplyLoginAndNothingWithoutIt() throws ProviderException {
        aReferenceThatKeepsResults();
        assertThat(this.databases.drop("rewind-bank", "sgc_results", "q_1")).isFalse();
        verify(this.provider, never()).open(any(), any());

        this.environment.setProperty("sgc.gateway.references.rewind-bank.apply-user", "sgc_apply");
        this.environment.setProperty("sgc.gateway.references.rewind-bank.apply-password", "env:SGC_APPLY_PASSWORD");
        when(this.secrets.read(any())).thenReturn(Secret.of("apply-secret"));
        assertThat(this.databases.drop("rewind-bank", "sgc_results", "q_1")).isTrue();
        final ArgumentCaptor<LoginCredentials> login = ArgumentCaptor.forClass(LoginCredentials.class);
        verify(this.provider).open(any(), login.capture());
        assertThat(login.getValue().user()).isEqualTo("sgc_apply");
        verify(this.session).execute("DROP TABLE q_1");
        verify(this.session).close();
        assertThat(this.databases.drop("unknown", "sgc_results", "q_1")).isFalse();
    }
}
