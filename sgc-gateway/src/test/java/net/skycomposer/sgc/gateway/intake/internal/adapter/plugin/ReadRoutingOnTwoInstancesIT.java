package net.skycomposer.sgc.gateway.intake.internal.adapter.plugin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;

import net.skycomposer.sgc.database.spi.StatementResult;
import net.skycomposer.sgc.gateway.LoggedAsynchronousWrites;
import net.skycomposer.sgc.gateway.ReferenceLogAppliers;
import net.skycomposer.sgc.gateway.TestConfigurationDatabase;
import net.skycomposer.sgc.gateway.TestProtocolConnector;
import net.skycomposer.sgc.gateway.intake.application.port.SchemaConfigurations;
import net.skycomposer.sgc.gateway.intake.application.port.StatementGrammar;
import net.skycomposer.sgc.gateway.intake.application.service.StatementRouterUseCase;
import net.skycomposer.sgc.gateway.intake.domain.ReadFloor;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;
import net.skycomposer.sgc.testsupport.SharedTestDatabase;

/**
 * Two gateway instances, each with its own router and its own apply sessions, route the reads of one session by the same
 * rule: both read the applied positions from the real reference and subscriber databases just before each read, so
 * neither answers from a database behind the session's floor, and a subscriber that catches up serves both at once
 * (ADR-52, ADR-84).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ReadRoutingOnTwoInstancesIT {
    private static final String REFERENCE = "rewind-bank";
    private static final String COPY = TestProtocolConnector.SUBSCRIBER;
    private static final StatementResult ANSWERED = new StatementResult.UpdateCount(0);

    private final String schema = "routed_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12)
            .toLowerCase(Locale.ROOT);
    private final List<ProviderReadPositions> positions = new ArrayList<>();
    private StatementRouterUseCase first;
    private StatementRouterUseCase second;

    @Autowired
    private StatementGrammar grammar;
    @Autowired
    private ReferenceLogAppliers appliers;

    @DynamicPropertySource
    static void gateway(final DynamicPropertyRegistry registry) {
        TestConfigurationDatabase.register(registry);
        TestProtocolConnector.register(registry);
    }

    @BeforeEach
    void twoInstances() throws Exception {
        for (final String database : List.of(REFERENCE, COPY)) {
            try (var session = this.appliers.open(database).orElseThrow()) {
                session.position(this.schema);
            }
        }
        this.first = instance();
        this.second = instance();
        applied(REFERENCE, 0);
        applied(COPY, 0);
    }

    @AfterEach
    void forgetTheSchema() throws SQLException {
        this.positions.forEach(ProviderReadPositions::close);
        for (final String database : List.of(REFERENCE, COPY)) {
            asApplyLogin(database, "DELETE FROM "
                    + TestProtocolConnector.APPLY_USER + ".apply_position WHERE schema_name = '" + this.schema + "'");
        }
    }

    /** Runs a statement as the database's apply login, which owns its apply positions. */
    private static void asApplyLogin(final String database, final String sql) throws SQLException {
        final PostgreSQLContainer container = SharedTestDatabase.container();
        final Properties login = new Properties();
        login.setProperty("user", TestProtocolConnector.APPLY_USER);
        login.setProperty("password", TestProtocolConnector.APPLY_PASSWORD);
        final String name = COPY.equals(database) ? TestProtocolConnector.SUBSCRIBER_DATABASE
                : container.getDatabaseName();
        try (java.sql.Connection apply = DriverManager.getConnection("jdbc:postgresql://" + container.getHost() + ":"
                + container.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT) + "/" + name, login);
                java.sql.Statement statement = apply.createStatement()) {
            statement.execute(sql);
        }
    }

    private StatementRouterUseCase instance() {
        final SchemaConfigurations configurations = mock(SchemaConfigurations.class);
        when(configurations.find(anySet())).thenAnswer(call -> Map.of(this.schema,
                new SchemaConfiguration(this.schema, SchemaMode.EXCLUSIVE_REPLICABLE, REFERENCE)));
        final LoggedAsynchronousWrites log = mock(LoggedAsynchronousWrites.class);
        when(log.logs()).thenReturn(List.of(new LoggedAsynchronousWrites.SchemaLog(REFERENCE, this.schema, 9)));
        final ProviderReadPositions own = new ProviderReadPositions(this.appliers, log);
        this.positions.add(own);
        return new StatementRouterUseCase(this.grammar, configurations,
                () -> Map.of(this.schema, List.of(REFERENCE, COPY)), own, REFERENCE, Duration.ofMillis(300));
    }

    private void applied(final String database, final long position) throws SQLException {
        asApplyLogin(database, "INSERT INTO "
                + TestProtocolConnector.APPLY_USER + ".apply_position (schema_name, position, term) VALUES ('"
                + this.schema + "', " + position + ", 1) ON CONFLICT (schema_name) DO UPDATE SET position = "
                + "excluded.position");
    }

    private String route(final StatementRouterUseCase router, final ReadFloor floor) throws Exception {
        final StatementRouterUseCase.Plan plan = router
                .plan("SELECT count(*) FROM " + this.schema + ".transfers", "public", true).orElseThrow();
        return router.read(plan, floor, OptionalLong.empty(), "teller", false, database -> ANSWERED).database();
    }

    // [itest -> dsn~read-write-routing~1]
    @Test
    void bothInstancesRouteTheSameSessionsReadsByTheSameRuleAtTheSameMoment() throws Exception {
        applied(REFERENCE, 5);
        applied(COPY, 3);
        final ReadFloor read = ReadFloor.none().raisedTo(5);

        try (ExecutorService both = Executors.newVirtualThreadPerTaskExecutor()) {
            final List<Callable<String>> reads = new ArrayList<>();
            for (int each = 0; each < 10; each++) {
                reads.add(() -> route(this.first, read));
                reads.add(() -> route(this.second, read));
            }
            for (final Future<String> answered : both.invokeAll(reads)) {
                assertThat(answered.get()).isEqualTo(REFERENCE);
            }
        }
        assertThat(route(this.first, ReadFloor.none().raisedTo(3))).isEqualTo(COPY);
        assertThat(route(this.second, ReadFloor.none().raisedTo(3))).isEqualTo(COPY);

        applied(COPY, 5);

        assertThat(route(this.first, read)).isEqualTo(COPY);
        assertThat(route(this.second, read)).isEqualTo(COPY);
    }

    // [itest -> dsn~read-write-routing~1]
    @Test
    void aSessionThatReadOnOneInstanceIsNeverAnsweredBehindItOnTheOther() throws Exception {
        applied(REFERENCE, 6);
        applied(COPY, 6);
        final StatementRouterUseCase.Plan plan = this.first
                .plan("SELECT count(*) FROM " + this.schema + ".transfers", "public", true).orElseThrow();
        final StatementRouterUseCase.Answer onFirst = this.first.read(plan, ReadFloor.none(), OptionalLong.empty(),
                "teller", false, database -> ANSWERED);
        assertThat(onFirst.database()).isEqualTo(COPY);
        assertThat(onFirst.boundary()).isEqualTo(6);

        applied(COPY, 4);

        final StatementRouterUseCase.Answer onSecond = this.second.read(plan, ReadFloor.none(), OptionalLong.empty(),
                "teller", true, database -> ANSWERED);
        assertThat(onSecond.database()).isEqualTo(REFERENCE);
        assertThat(onSecond.boundary()).isEqualTo(6);
    }
}
