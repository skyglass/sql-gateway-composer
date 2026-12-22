package net.skycomposer.sgc.gateway.intake.internal.adapter.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.util.List;
import java.util.ServiceLoader;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.StatementAnalyzer;
import net.skycomposer.sgc.database.spi.StatementKind;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class PluginStatementGrammarTest {

    @Test
    void itAnalyzesWithTheGrammarOfTheNamedPlugin() {
        assertThat(new PluginStatementGrammar("postgresql").analyze("DELETE FROM s.t").kind())
                .isEqualTo(StatementKind.WRITE);
    }

    // [utest -> dsn~provider-rewrites-writes-into-typed-slots~1]
    @Test
    void itPinsAWriteWithTheProviderOfTheNamedPlugin() {
        assertThat(new PluginStatementGrammar("postgresql").pin("INSERT INTO s.t VALUES (now())"))
                .hasValueSatisfying(pinned -> assertThat(pinned.rewritten()).isEqualTo("INSERT INTO s.t VALUES ($1)"));
    }

    @Test
    void theConfiguredGrammarKeepsItsAnalysesAndCountsThem() {
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final PluginStatementGrammar grammar = new PluginStatementGrammar("postgresql", 200, 10, 100, registry);
        assertThat(grammar.analyze("DELETE FROM s.t")).isSameAs(grammar.analyze("DELETE FROM s.t"));
        assertThat(registry.counter(AnalysisCache.CACHE, "result", "hit").count()).isEqualTo(1);
    }

    @Test
    void itChoosesTheAnalyzerOfTheNamedPluginAmongOthers() {
        final StatementAnalyzer postgresql = ServiceLoader.load(StatementAnalyzer.class).findFirst().orElseThrow();
        final StatementAnalyzer other = (StatementAnalyzer) java.lang.reflect.Proxy.newProxyInstance(
                StatementAnalyzer.class.getClassLoader(), new Class<?>[] {StatementAnalyzer.class},
                (proxy, method, arguments) -> method.getName().equals("name") ? "other" : null);
        final PluginStatementGrammar grammar = new PluginStatementGrammar(postgresql.name(), List.of(other,
                postgresql), 200, new AnalysisCache(1, 100, new SimpleMeterRegistry()));
        assertThat(grammar.analyze("DELETE FROM s.t").kind()).isEqualTo(StatementKind.WRITE);
    }

    @Test
    void aMissingPluginIsRefusedWithItsName() {
        assertThatIllegalStateException().isThrownBy(() -> new PluginStatementGrammar("oracle", List.of(), 200, null))
                .withMessageStartingWith("E-SGC-22").withMessageContaining("oracle")
                .withMessageContaining("sgc.gateway.database");
    }
}
