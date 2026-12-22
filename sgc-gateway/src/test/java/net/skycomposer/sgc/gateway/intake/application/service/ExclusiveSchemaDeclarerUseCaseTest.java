package net.skycomposer.sgc.gateway.intake.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.gateway.intake.application.port.DatabaseInspector;
import net.skycomposer.sgc.gateway.intake.application.port.SessionAccess;
import net.skycomposer.sgc.gateway.intake.domain.ClientSession;
import net.skycomposer.sgc.gateway.intake.domain.DatabaseInspection;
import net.skycomposer.sgc.gateway.intake.domain.DatabaseState;
import net.skycomposer.sgc.gateway.intake.domain.ExclusiveDeclaration;
import net.skycomposer.sgc.gateway.intake.domain.GatewayStatement;
import net.skycomposer.sgc.gateway.intake.domain.Refusal;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;
import net.skycomposer.sgc.gateway.intake.domain.SessionFacts;

// [utest -> dsn~exclusive-replicable-virtual-schemas~1]
class ExclusiveSchemaDeclarerUseCaseTest {
    private static final String REFERENCE = "rewind-bank";
    private static final String COPY = "rewind-bank-copy";
    private static final ClientSession SESSION = new ClientSession(REFERENCE, "public");
    private static final GatewayStatement.DeclareExclusive DECLARE = new GatewayStatement.DeclareExclusive("bank",
            List.of(REFERENCE, COPY), Optional.empty());

    private final InMemorySchemaConfigurations configurations = new InMemorySchemaConfigurations();
    private final Inspections inspector = new Inspections();
    private final ExclusiveSchemaDeclarerUseCase declarer = new ExclusiveSchemaDeclarerUseCase(this.configurations,
            this.inspector);
    private boolean inTransaction;
    private final SessionAccess access = schemas -> new SessionFacts("dana", this.inTransaction, Set.of());

    @Test
    void declaresTheSchemaOnEveryDatabaseAfterInspectingEachWithTheDeclarersRole() {
        assertThat(this.declarer.declare(DECLARE, SESSION, this.access)).isInstanceOf(
                ExclusiveDeclaration.Declared.class);
        assertThat(this.inspector.inspected).containsExactly(REFERENCE + " bank dana", COPY + " bank dana");
        assertThat(this.configurations.all()).singleElement().satisfies(declaration -> {
            assertThat(declaration.configuration()).isEqualTo(new SchemaConfiguration("bank",
                    SchemaMode.EXCLUSIVE_REPLICABLE, REFERENCE));
            assertThat(declaration.databases()).containsExactly(Map.entry(REFERENCE, DatabaseState.READY),
                    Map.entry(COPY, DatabaseState.READY));
        });
        assertThat(this.configurations.audit).containsExactly("dana declared bank");
    }

    @Test
    void refusesBeforeInspectingAndWritesNothingForAnUnfitDatabase() {
        this.inTransaction = true;
        assertThat(refusal()).startsWith("E-SGC-30:");
        this.inTransaction = false;
        this.inspector.found.put(COPY, DatabaseInspection.unanswered(COPY));
        assertThat(refusal()).startsWith("E-SGC-162:");
        assertThat(this.configurations.all()).isEmpty();
        this.inspector.found.clear();
        this.declarer.declare(DECLARE, SESSION, this.access);
        this.inspector.inspected.clear();
        assertThat(refusal()).startsWith("E-SGC-159:");
        assertThat(this.inspector.inspected).isEmpty();
    }

    @Test
    void refusesTheSecondOfTwoDeclarationsThatInspectedAtTheSameMoment() {
        this.inspector.beforeAnswer = () -> this.configurations.declareExclusive(new SchemaConfiguration("bank",
                SchemaMode.EXCLUSIVE_REPLICABLE, REFERENCE), "other", Map.of(REFERENCE, DatabaseState.READY));
        assertThat(refusal()).startsWith("E-SGC-159:");
    }

    @Test
    void endsADeclarationOnceAndRefusesTheRest() {
        assertThat(this.declarer.end(new GatewayStatement.EndExclusive("bank"), this.access)).map(Refusal::message)
                .hasValueSatisfying(message -> assertThat(message).startsWith("E-SGC-161:"));
        this.declarer.declare(DECLARE, SESSION, this.access);
        this.inTransaction = true;
        assertThat(this.declarer.end(new GatewayStatement.EndExclusive("bank"), this.access)).isPresent();
        this.inTransaction = false;
        assertThat(this.declarer.end(new GatewayStatement.EndExclusive("bank"), this.access)).isEmpty();
        assertThat(this.configurations.all()).isEmpty();
    }

    @Test
    void anEndThatAnotherInstanceCompletedFirstIsRefused() {
        this.declarer.declare(DECLARE, SESSION, this.access);
        final InMemorySchemaConfigurations racing = new InMemorySchemaConfigurations() {
            @Override
            public boolean endExclusive(final String schema, final String endedBy) {
                return false;
            }
        };
        racing.stored.putAll(this.configurations.stored);
        assertThat(new ExclusiveSchemaDeclarerUseCase(racing, this.inspector)
                .end(new GatewayStatement.EndExclusive("bank"), this.access)).isPresent();
    }

    @Test
    void checksEveryDatabaseOfEveryExclusiveSchemaAndRecordsWhatChanged() {
        this.configurations.save(new SchemaConfiguration("accounts", SchemaMode.BUFFERED, REFERENCE), "teller");
        this.declarer.declare(DECLARE, SESSION, this.access);
        assertThat(this.declarer.checkReadiness()).isEmpty();
        this.inspector.found.put(REFERENCE, DatabaseInspection.unanswered(REFERENCE));
        this.inspector.found.put(COPY, new DatabaseInspection(COPY, true, true, true, 0, Set.of("teller"), List.of()));
        assertThat(this.declarer.checkReadiness()).satisfiesExactly(
                unreachable -> assertThat(unreachable).contains("'bank'", "'" + REFERENCE + "'", "unreachable"),
                deviating -> assertThat(deviating).startsWith("E-SGC-158:").contains("'" + COPY + "'", "teller"));
        assertThat(this.configurations.stored.get("bank").databases()).containsExactly(
                Map.entry(REFERENCE, DatabaseState.UNREACHABLE), Map.entry(COPY, DatabaseState.DEVIATING));
    }

    private String refusal() {
        final ExclusiveDeclaration declared = this.declarer.declare(DECLARE, SESSION, this.access);
        assertThat(declared).isInstanceOf(ExclusiveDeclaration.Refused.class);
        return ((ExclusiveDeclaration.Refused) declared).refusal().message();
    }

    /** The inspections of the test's databases, each fit unless the test found otherwise. */
    private static final class Inspections implements DatabaseInspector {
        private final Map<String, DatabaseInspection> found = new HashMap<>();
        private final List<String> inspected = new ArrayList<>();
        private Runnable beforeAnswer = () -> { };

        @Override
        public List<String> databases() {
            return List.of(REFERENCE, COPY);
        }

        @Override
        public DatabaseInspection inspect(final String database, final String schema, final String declarer) {
            this.inspected.add(database + " " + schema + " " + declarer);
            this.beforeAnswer.run();
            this.beforeAnswer = () -> { };
            return this.found.getOrDefault(database, new DatabaseInspection(database, true, true, true, 0, Set.of(),
                    List.of()));
        }
    }
}
