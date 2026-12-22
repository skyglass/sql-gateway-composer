package net.skycomposer.sgc.database.spi;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** What a provider or an analyzer that adds nothing of its own offers. */
class SpiDefaultsTest {
    @Test
    void aProviderWithoutExtrasOffersNoServerAnalyzerDialectOrCatalog() {
        final DatabaseProvider provider = new DatabaseProvider() {
            @Override
            public String name() {
                return "plain";
            }

            @Override
            public Set<ProviderCapability> capabilities() {
                return Set.of();
            }

            @Override
            public ProviderSession open(final ProviderEndpoint endpoint, final LoginCredentials login) {
                throw new UnsupportedOperationException();
            }
        };
        assertThat(provider.sharesConnectionsBetweenTransactions()).isFalse();
        assertThat(provider.wireProtocolServer()).isEmpty();
        assertThat(provider.statementAnalyzer()).isEmpty();
        assertThat(provider.sqlDialect()).isEmpty();
        assertThat(provider.structureCatalog()).isEmpty();
        assertThat(provider.resultTables()).isEmpty();
        assertThat(provider.logApplier()).isEmpty();
        assertThat(provider.nativeTransactionLogReader()).isEmpty();
        assertThat(provider.ownCommitMarker()).isEmpty();
        assertThat(provider.captureReadiness()).isEmpty();
    }

    @Test
    void aSessionWithoutExtrasKeepsNoLoginAndRunsNoReads() {
        final ClientSessionAccess access = schemas -> new ClientSessionFacts("teller", false, Set.of());
        assertThat(access.roleChanged()).isFalse();
        assertThat(access.keptLogin()).isEmpty();
        assertThat(access.login()).isEmpty();
        assertThat(access.settings()).isEqualTo(SessionSettings.none());
        final ClientStatements statements = (statement, searchPath, role) -> Optional.of(
                new GatewayAnswer.Refused("0A000", role.login()));
        assertThat(statements.decide(ClientStatement.unbound("SELECT 1", ClientStatement.Transaction.NONE),
                SessionSearchPath.of("bank"), SessionRole.of("teller"), SessionSettings.none()))
                .contains(new GatewayAnswer.Refused("0A000", "teller"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> access.rows("SELECT 1"))
                .isInstanceOf(ProviderException.class);
    }

    @Test
    void aSessionWhoseProviderDoesNotTrackSettingsHasNone() throws ProviderException {
        final ProviderSession plain = (ProviderSession) java.lang.reflect.Proxy.newProxyInstance(
                ProviderSession.class.getClassLoader(), new Class<?>[] {ProviderSession.class},
                java.lang.reflect.InvocationHandler::invokeDefault);
        assertThat(plain.settings()).isEqualTo(SessionSettings.none());
    }

    @Test
    void aCatalogThatCannotTellLetsNoLoginWrite() throws ProviderException {
        final StructureCatalog catalog = new StructureCatalog() {
            @Override
            public boolean schemaExists(final ProviderSession session, final String schema) {
                return true;
            }

            @Override
            public java.util.Optional<RelationStructure> relation(final ProviderSession session, final String schema,
                    final String name) {
                return java.util.Optional.empty();
            }

            @Override
            public java.util.List<FunctionArity> functions(final ProviderSession session, final String schema,
                    final String name) {
                return java.util.List.of();
            }

            @Override
            public boolean typeExists(final ProviderSession session, final String schema, final String name) {
                return false;
            }
        };
        assertThat(catalog.mayWrite(null, "apply", "transfers")).isFalse();
        assertThat(catalog.writesThroughGateway(null, "teller", RelationName.of("bank", "transfers"), Set.of("INSERT")))
                .isFalse();
    }

    @Test
    void anAnalyzerWithoutANestingLimitAnalyzesEveryStatement() {
        final StatementAnalysis analysis = new StatementAnalysis(StatementKind.WRITE, Set.of());
        final StatementAnalyzer analyzer = new StatementAnalyzer() {
            @Override
            public String name() {
                return "plain";
            }

            @Override
            public StatementAnalysis analyze(final String sql) {
                return analysis;
            }
        };
        assertThat(analyzer.analyze("UPDATE transfers.transfer SET amount = 1", 1)).isSameAs(analysis);
        assertThat(analyzer.pin("UPDATE transfers.transfer SET amount = 1")).isEmpty();
        assertThat(analysis.references()).isEqualTo(StructureReferences.none());
    }
}
