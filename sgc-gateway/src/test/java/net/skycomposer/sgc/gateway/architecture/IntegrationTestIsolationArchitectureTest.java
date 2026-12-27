package net.skycomposer.sgc.gateway.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Tags;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaConstructorCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;

import net.skycomposer.sgc.testsupport.RepositoryFiles;

/**
 * Integration tests run in groups by the Docker environment they need (ADR-35). A test that starts a container of its
 * own, other than the shared PostgreSQL and the shared Keycloak, directly or through a fixture, carries the tag
 * {@code ReverseProxy}; one that needs the shared Keycloak ({@code KeycloakFixture}) carries {@code Keycloak}. Each tag
 * selects the Failsafe execution of its group. A test gets its roles and grants from a DBA fixture of its own, which
 * applies the user guide's database setup through {@code FreshDatabaseSetup} (ADR-59): no test writes the SQL of a role
 * or a grant itself.
 */
class IntegrationTestIsolationArchitectureTest {
    private static final String KEYCLOAK = "Keycloak";
    private static final String REVERSE_PROXY = "ReverseProxy";
    private static final String KEYCLOAK_FIXTURE = "net.skycomposer.sgc.testsupport.KeycloakFixture";
    private static final String SHARED_DATABASE = "org.testcontainers.postgresql.PostgreSQLContainer";
    /**
     * Tests whose role and grant SQL is their subject, not their setup: statements a parser reads, the collision
     * handling of concurrent grants, the grants the catalog reads, a grant a subscriber lacks, and this rule's own
     * examples.
     */
    private static final Set<String> ROLE_SQL_IS_THE_SUBJECT = Set.of("PostgresqlStatementAnalyzerTest.java",
            "DatabaseCollisionsTest.java", "SharedTestDatabaseIT.java", "PostgresqlStructureCatalogIT.java", "FreshDatabaseSetupTest.java", "DbaProvidesIdentitiesArchitectureTest.java",
            "IntegrationTestIsolationArchitectureTest.java", "StatementRouterUseCaseAcceptanceTest.java");

    static ArchRule testsCarryTheTagOfTheirEnvironment(final JavaClasses classes) {
        return classes().that(declareTests()).should(carryTheTagOfTheirEnvironment(classes)).allowEmptyShould(true)
                .because("ADR-35: each group of integration tests shares its Docker environment");
    }

    // [utest -> dsn~shared-test-database-container~1]
    @Test
    void testsCarryTheTagOfTheirDockerEnvironment() {
        testsCarryTheTagOfTheirEnvironment(ProductionClasses.TESTS).check(ProductionClasses.TESTS);
    }

    // [utest -> dsn~shared-test-database-container~1]
    @Test
    void detectsAnUntaggedTestThatStartsAContainer() {
        final JavaClasses fixture = new ClassFileImporter().withImportOption(ImportOption.Predefined.ONLY_INCLUDE_TESTS)
                .importPackages("net.skycomposer.fixtures.isolation");
        assertThatThrownBy(() -> testsCarryTheTagOfTheirEnvironment(fixture).check(fixture))
                .hasMessageContaining("UntaggedContainerIT").hasMessageNotContaining("TaggedContainerIT");
    }

    // [utest -> dsn~dba-provides-identities~1]
    @Test
    void testsTakeTheirRolesAndGrantsFromTheUserGuidesSetup() {
        final List<Path> tests = SqlLiterals.sourceRoots(RepositoryFiles.root(), "test");
        assertThat(tests).isNotEmpty();
        assertThat(SqlLiterals.findings(tests, SqlLiterals.ROLES_AND_GRANTS, ROLE_SQL_IS_THE_SUBJECT))
                .as("ADR-59: a DBA fixture applies the user guide's setup through FreshDatabaseSetup").isEmpty();
    }

    // [utest -> dsn~dba-provides-identities~1]
    @Test
    void detectsATestThatGrantsItself(@TempDir final Path sources) throws IOException {
        Files.writeString(sources.resolve("GrantingIT.java"),
                "class GrantingIT { String sql = \"GRANT USAGE ON SCHEMA accounts TO teller\"; }");
        Files.writeString(sources.resolve("FixtureIT.java"),
                "class FixtureIT { String part = \"client-writes\"; String step = \"the DBA granted CREATE\"; }");
        assertThat(SqlLiterals.findings(List.of(sources), SqlLiterals.ROLES_AND_GRANTS, ROLE_SQL_IS_THE_SUBJECT))
                .containsExactly("GrantingIT.java");
    }

    private static ArchCondition<JavaClass> carryTheTagOfTheirEnvironment(final JavaClasses classes) {
        return new ArchCondition<>("carry the tag of their Docker environment") {
            @Override
            public void check(final JavaClass test, final ConditionEvents events) {
                final Set<String> environment = environment(test, classes, new HashSet<>());
                final String needed = environment.contains(REVERSE_PROXY) ? REVERSE_PROXY
                        : environment.contains(KEYCLOAK) ? KEYCLOAK : null;
                if (needed != null && !tags(test).contains(needed)) {
                    events.add(SimpleConditionEvent.violated(test,
                            test.getName() + " starts containers of its own but is not tagged " + needed));
                }
            }
        };
    }

    /** The environments a class needs, itself or through the fixtures (classes without tests) it uses. */
    private static Set<String> environment(final JavaClass type, final JavaClasses tests, final Set<JavaClass> visited) {
        final Set<String> environment = new HashSet<>();
        if (!visited.add(type)) {
            return environment;
        }
        if (KEYCLOAK_FIXTURE.equals(type.getName())) {
            environment.add(KEYCLOAK);
            return environment;
        }
        for (final JavaConstructorCall call : type.getConstructorCallsFromSelf()) {
            final JavaClass started = call.getTargetOwner();
            if (started.isAssignableTo(GenericContainer.class) && !started.isAssignableTo(SHARED_DATABASE)) {
                environment.add(REVERSE_PROXY);
            }
        }
        for (final Dependency dependency : type.getDirectDependenciesFromSelf()) {
            final JavaClass target = dependency.getTargetClass();
            if (tests.contain(target.getName()) && !declareTests().test(target)) {
                environment.addAll(environment(target, tests, visited));
            }
        }
        return environment;
    }

    private static Set<String> tags(final JavaClass test) {
        return Stream.concat(test.tryGetAnnotationOfType(Tags.class).stream().flatMap(tags -> Stream.of(tags.value())),
                test.tryGetAnnotationOfType(Tag.class).stream()).map(Tag::value).collect(Collectors.toSet());
    }

    private static DescribedPredicate<JavaClass> declareTests() {
        return DescribedPredicate.describe("declare tests", type -> type.getMethods().stream()
                .anyMatch(method -> method.isAnnotatedWith(Test.class)
                        || method.isAnnotatedWith("org.junit.jupiter.params.ParameterizedTest")));
    }
}
