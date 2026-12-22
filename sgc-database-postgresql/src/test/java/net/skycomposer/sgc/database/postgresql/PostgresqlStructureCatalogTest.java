package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.ResultColumn;
import net.skycomposer.sgc.database.spi.ResultRows;
import net.skycomposer.sgc.database.spi.StructureCatalog.ColumnType;
import net.skycomposer.sgc.database.spi.StructureCatalog.TypeAssignments;
import net.skycomposer.sgc.database.spi.StructureCatalog.TypeCategory;
import net.skycomposer.sgc.database.spi.StatementResult;
import net.skycomposer.sgc.database.spi.StructureCatalog.FunctionArity;
import net.skycomposer.sgc.database.spi.StructureCatalog.RelationStructure;

/** Reads the catalog's answers into structures; {@code PostgresqlStructureCatalogIT} runs the queries on PostgreSQL. */
class PostgresqlStructureCatalogTest {
    private final PostgresqlStructureCatalog catalog = new PostgresqlStructureCatalog();

    @Test
    void readsARelationsColumnsItsCompositeColumnsAndTheirTypes() throws Exception {
        final ProviderSession session = answering(Map.of("pg_attribute", List.of(
                List.of("id", false, "pg_catalog", "int4", "N", "b", -1),
                List.of("iban", true, "pg_catalog", "varchar", "S", "b", 38),
                List.of("payee", true, "transfers", "party", "C", "c", -1),
                List.of("nested", true, "transfers", "amount", "N", "d", -1),
                new ArrayList<>(java.util.Arrays.asList(null, null, null, null, null, null, null)))));
        assertThat(this.catalog.relation(session, "transfers", "transfer")).contains(new RelationStructure("transfers",
                "transfer", Set.of("id", "iban", "payee", "nested"), Set.of("iban", "payee", "nested"), Map.of(
                        "id", new ColumnType("pg_catalog", "int4", TypeCategory.NUMERIC, OptionalInt.empty()),
                        "iban", new ColumnType("pg_catalog", "varchar", TypeCategory.STRING, OptionalInt.of(34)),
                        "payee", new ColumnType("transfers", "party", TypeCategory.OTHER, OptionalInt.empty()))));
        assertThat(this.catalog.relation(answering(Map.of()), "transfers", "transfr")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"B, bool, BOOLEAN", "D, date, DATETIME", "T, interval, DATETIME", "S, bpchar, STRING",
            "U, uuid, OTHER"})
    void readsTheCategoryOfAType(final String category, final String type, final TypeCategory expected)
            throws Exception {
        final ProviderSession session = answering(Map.of("pg_attribute", List.of(List.of("c", false, "pg_catalog",
                type, category, "b", -1))));
        assertThat(this.catalog.relation(session, "s", "t")).hasValueSatisfying(relation -> assertThat(relation
                .types().get("c").category()).isEqualTo(expected));
    }

    @Test
    void readsTheAssignmentCastsAndTheNumberTypes() throws Exception {
        final ProviderSession session = answering(Map.of("pg_cast", List.of(List.of("pg_catalog.int4",
                "pg_catalog.numeric")), "typcategory = 'N'", List.of(List.of("pg_catalog.int4"))));
        assertThat(this.catalog.assignments(session)).contains(new TypeAssignments(Set.of(new TypeAssignments.Cast(
                "pg_catalog.int4", "pg_catalog.numeric")), Set.of("pg_catalog.int4")));
    }

    @Test
    void readsTheTablesTheirDefaultSequencesAndEachLoginsPrivilegesOfASchema() throws Exception {
        final ProviderSession session = session(sql -> new StatementResult.Rows(rows(grantRows(sql))));
        assertThat(this.catalog.grants(session, "bank")).contains(new net.skycomposer.sgc.database.spi.SchemaGrants(
                "bank", List.of(new net.skycomposer.sgc.database.spi.SchemaGrants.Table("accounts", List.of("id",
                        "owner"), true, Map.of("id", "bank.accounts_id_seq"))),
                Map.of("teller", new net.skycomposer.sgc.database.spi.SchemaGrants.RoleGrants(Map.of("accounts",
                        new net.skycomposer.sgc.database.spi.SchemaGrants.TablePrivileges(Set.of("id", "owner"),
                                Set.of("owner"), Set.of(), true, false)), Set.of("bank.accounts_id_seq")),
                        "auditor", new net.skycomposer.sgc.database.spi.SchemaGrants.RoleGrants(Map.of(), Set.of()))));
        assertThat(this.catalog.grants(answering(Map.of()), "gone")).isEmpty();
    }

    private static List<List<Object>> grantRows(final String sql) {
        if (sql.contains("relrowsecurity")) {
            return List.of(List.of("accounts", "id", true, "bank.accounts_id_seq"),
                    new ArrayList<>(java.util.Arrays.asList("accounts", "owner", true, null)));
        }
        if (sql.contains("has_column_privilege")) {
            return List.of(List.of("teller", "accounts", "id", true, false, false, true, false),
                    List.of("teller", "accounts", "owner", true, true, false, true, false));
        }
        if (sql.contains("SELECT DISTINCT r.rolname, sn.nspname")) {
            return List.of(List.of("teller", "bank.accounts_id_seq"));
        }
        if (sql.contains("SELECT r.rolname FROM pg_catalog.pg_roles r JOIN")) {
            return List.of(List.of("teller"), List.of("auditor"));
        }
        return sql.contains("pg_namespace WHERE") ? List.of(List.of(1)) : List.of();
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void readsWhetherTheDeclarerMayDeclareASchemaHowManyRelationsItHoldsAndItsOtherWriters() throws Exception {
        final ProviderSession session = answering(Map.of("nspowner", List.of(List.of(true)), "count(*)",
                List.of(List.of(2L)), "WITH s AS", List.of(List.of("teller"), List.of("auditor"))));
        assertThat(this.catalog.writers(session, "bank", "dana", "sgc_apply")).contains(
                new net.skycomposer.sgc.database.spi.StructureCatalog.SchemaWriters(true, 2, Set.of("auditor",
                        "teller")));
        assertThat(this.catalog.writers(answering(Map.of()), "gone", "dana", "sgc_apply")).isEmpty();
    }

    @Test
    void delegatesTheLiteralRulesToThePlugin() {
        assertThat(this.catalog.literalRefusal(new ColumnType("pg_catalog", "int4", TypeCategory.NUMERIC,
                OptionalInt.empty()), "eleven")).contains("22P02");
    }

    @Test
    void readsTheAritiesOfAFunctionAndWhetherASchemaOrATypeExists() throws Exception {
        final ProviderSession session = answering(Map.of("pg_proc", List.of(List.of(2, 1, false), List.of(1, 0, true)),
                "pg_namespace WHERE", List.of(List.of(1)), "pg_type t JOIN", List.of(List.of(1))));
        assertThat(this.catalog.functions(session, "transfers", "fee")).containsExactly(new FunctionArity(2, 1, false),
                new FunctionArity(1, 0, true));
        assertThat(this.catalog.schemaExists(session, "transfers")).isTrue();
        assertThat(this.catalog.typeExists(session, "transfers", "party")).isTrue();
        assertThat(this.catalog.schemaExists(answering(Map.of()), "nosuch")).isFalse();
    }

    @Test
    void readsWhetherALoginMayWriteASchema() throws Exception {
        assertThat(this.catalog.mayWrite(answering(Map.of("has_schema_privilege", List.of(List.of(1)))), "apply",
                "transfers")).isTrue();
        assertThat(this.catalog.mayWrite(answering(Map.of()), "apply", "transfers")).isFalse();
    }

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void readsWhetherALoginWritesATableOnlyThroughTheGateway() throws Exception {
        final ProviderSession member = answering(Map.of("NOT m.set_option", List.of(List.of(1))));
        final RelationName table = RelationName.of("bank", "transfers");
        assertThat(this.catalog.writesThroughGateway(member, "teller", table, Set.of("INSERT", "UPDATE"))).isTrue();
        assertThat(this.catalog.writesThroughGateway(answering(Map.of()), "teller", table, Set.of("INSERT")))
                .isFalse();
        assertThat(this.catalog.writesThroughGateway(member, "teller", RelationName.of(null, "transfers"),
                Set.of("INSERT"))).isFalse();
        assertThat(this.catalog.writesThroughGateway(member, "teller", table, Set.of())).isFalse();
        assertThat(this.catalog.writesThroughGateway(member, "teller", table, Set.of("TRUNCATE"))).isFalse();
    }

    @Test
    void aStatementWithoutRowsAnswersNothing() throws Exception {
        final ProviderSession session = session(sql -> new StatementResult.UpdateCount(0));
        assertThat(this.catalog.functions(session, "transfers", "fee")).isEmpty();
    }

    /** A session whose statements answer the rows of the first key their SQL contains, in chunks of one. */
    private static ProviderSession answering(final Map<String, List<List<Object>>> answers) {
        return session(sql -> new StatementResult.Rows(rows(answers.entrySet().stream()
                .filter(answer -> sql.contains(answer.getKey())).map(Map.Entry::getValue).findFirst()
                .orElse(List.of()))));
    }

    private static ResultRows rows(final List<List<Object>> all) {
        final List<List<Object>> left = new ArrayList<>(all);
        return new ResultRows() {
            @Override
            public List<ResultColumn> columns() {
                return List.of();
            }

            @Override
            public List<List<Object>> fetch(final int maximum) {
                return left.isEmpty() ? List.of() : List.of(left.removeFirst());
            }

            @Override
            public void close() {
                left.clear();
            }
        };
    }

    private static ProviderSession session(final java.util.function.Function<String, StatementResult> answer) {
        return (ProviderSession) Proxy.newProxyInstance(ProviderSession.class.getClassLoader(),
                new Class<?>[] {ProviderSession.class}, (proxy, method, arguments) -> {
                    if (!method.getName().equals("prepare")) {
                        throw new UnsupportedOperationException(method.getName());
                    }
                    final String sql = (String) arguments[0];
                    return Proxy.newProxyInstance(ProviderSession.class.getClassLoader(),
                            new Class<?>[] {ProviderSession.PreparedStatement.class}, (statement, call, values) -> switch (
                                    call.getName()) {
                                case "execute" -> answer.apply(sql);
                                case "close" -> null;
                                default -> throw new UnsupportedOperationException(call.getName());
                            });
                });
    }
}
