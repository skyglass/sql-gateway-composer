package net.skycomposer.sgc.database.postgresql;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.stream.Collectors;

import net.skycomposer.sgc.database.spi.ProviderException;
import net.skycomposer.sgc.database.spi.ProviderSession;
import net.skycomposer.sgc.database.spi.RelationName;
import net.skycomposer.sgc.database.spi.ResultRows;
import net.skycomposer.sgc.database.spi.SchemaGrants;
import net.skycomposer.sgc.database.spi.StatementResult;
import net.skycomposer.sgc.database.spi.StructureCatalog;

/**
 * Reads PostgreSQL's catalog for the checks of writes before they are buffered (ADR-208). The catalog login needs no
 * data rights: {@code pg_catalog} is readable by every role (ADR-206).
 */
final class PostgresqlStructureCatalog implements StructureCatalog {
    private static final int FETCH = 1000;
    private static final String SCHEMA = "SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ?";
    private static final String DECLARER = """
            SELECT CASE WHEN EXISTS (SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = ?)
                THEN pg_catalog.pg_has_role(?, n.nspowner, 'MEMBER') ELSE false END
            FROM pg_catalog.pg_namespace n WHERE n.nspname = ?""";
    private static final String RELATIONS = """
            SELECT count(*) FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = ?""";
    private static final String OTHER_WRITERS = """
            WITH s AS (SELECT oid FROM pg_catalog.pg_namespace WHERE nspname = ?),
            w AS (
                SELECT r.oid FROM pg_catalog.pg_roles r, s
                WHERE pg_catalog.has_schema_privilege(r.oid, s.oid, 'CREATE')
                    OR EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relnamespace = s.oid
                        AND c.relkind IN ('r', 'p')
                        AND pg_catalog.has_table_privilege(r.oid, c.oid, 'INSERT, UPDATE, DELETE, TRUNCATE'))
            )
            SELECT DISTINCT l.rolname FROM pg_catalog.pg_roles l JOIN w ON pg_catalog.pg_has_role(l.oid, w.oid, 'SET')
            WHERE l.rolcanlogin AND NOT l.rolsuper AND l.rolname <> ?
                AND NOT COALESCE(pg_catalog.pg_has_role(l.oid,
                    (SELECT a.oid FROM pg_catalog.pg_roles a WHERE a.rolname = ?), 'SET'), false)
            ORDER BY 1""";
    private static final String GATEWAY_WRITER = """
            SELECT 1 FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            JOIN pg_catalog.pg_auth_members m ON true
            JOIN pg_catalog.pg_roles l ON l.oid = m.member
            WHERE n.nspname = ? AND c.relname = ? AND l.rolname = ?
                AND NOT m.set_option AND NOT m.inherit_option
                AND pg_catalog.has_table_privilege(m.roleid, c.oid, ?)""";
    private static final Set<String> TABLE_PRIVILEGES = Set.of("INSERT", "UPDATE", "DELETE");
    private static final String MAY_WRITE = """
            SELECT 1 FROM pg_catalog.pg_namespace n
            WHERE n.nspname = ? AND EXISTS (SELECT 1 FROM pg_catalog.pg_roles r WHERE r.rolname = ?)
                AND pg_catalog.has_schema_privilege(?, n.oid, 'USAGE')
                AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_class c
                    WHERE c.relnamespace = n.oid AND c.relkind IN ('r', 'p')
                        AND NOT (pg_catalog.has_table_privilege(?, c.oid, 'INSERT')
                            AND pg_catalog.has_table_privilege(?, c.oid, 'UPDATE')
                            AND pg_catalog.has_table_privilege(?, c.oid, 'DELETE')))""";
    private static final String COLUMNS = """
            SELECT a.attname, t.typtype IN ('c', 'd'), bn.nspname, b.typname, b.typcategory, b.typtype,
                CASE WHEN t.typtype = 'd' THEN t.typtypmod ELSE a.atttypmod END
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            LEFT JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
            LEFT JOIN pg_catalog.pg_type t ON t.oid = a.atttypid
            LEFT JOIN pg_catalog.pg_type b ON b.oid = CASE WHEN t.typtype = 'd' THEN t.typbasetype ELSE t.oid END
            LEFT JOIN pg_catalog.pg_namespace bn ON bn.oid = b.typnamespace
            WHERE n.nspname = ? AND c.relname = ? AND c.relkind IN ('r', 'p', 'v', 'm', 'f')""";
    private static final String CASTS = """
            SELECT sn.nspname || '.' || s.typname, tn.nspname || '.' || t.typname FROM pg_catalog.pg_cast c
            JOIN pg_catalog.pg_type s ON s.oid = c.castsource JOIN pg_catalog.pg_namespace sn ON sn.oid = s.typnamespace
            JOIN pg_catalog.pg_type t ON t.oid = c.casttarget JOIN pg_catalog.pg_namespace tn ON tn.oid = t.typnamespace
            WHERE c.castcontext IN ('a', 'i')""";
    private static final String NUMERIC_TYPES = """
            SELECT n.nspname || '.' || t.typname FROM pg_catalog.pg_type t
            JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
            WHERE t.typcategory = 'N' AND t.typtype = 'b'""";
    private static final int VARIABLE_LENGTH_HEADER = 4;
    private static final String FUNCTIONS = """
            SELECT p.pronargs, p.pronargdefaults, p.provariadic <> 0 FROM pg_catalog.pg_proc p
            JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
            WHERE n.nspname = ? AND p.proname = ?""";
    private static final String GRANT_TABLES = """
            SELECT c.relname, a.attname, c.relrowsecurity,
                (SELECT sn.nspname || '.' || s.relname FROM pg_catalog.pg_attrdef d
                    JOIN pg_catalog.pg_depend dep ON dep.classid = 'pg_catalog.pg_attrdef'::pg_catalog.regclass
                        AND dep.objid = d.oid AND dep.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass
                    JOIN pg_catalog.pg_class s ON s.oid = dep.refobjid AND s.relkind = 'S'
                    JOIN pg_catalog.pg_namespace sn ON sn.oid = s.relnamespace
                    WHERE d.adrelid = c.oid AND d.adnum = a.attnum ORDER BY s.relname LIMIT 1)
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
            WHERE n.nspname = ? AND c.relkind IN ('r', 'p')
            ORDER BY c.relname, a.attnum""";
    private static final String GRANT_PRIVILEGES = """
            SELECT r.rolname, c.relname, a.attname,
                pg_catalog.has_column_privilege(r.oid, c.oid, a.attnum, 'SELECT'),
                pg_catalog.has_column_privilege(r.oid, c.oid, a.attnum, 'INSERT'),
                pg_catalog.has_column_privilege(r.oid, c.oid, a.attnum, 'UPDATE'),
                pg_catalog.has_table_privilege(r.oid, c.oid, 'DELETE'),
                r.rolsuper OR r.rolbypassrls
                    OR (pg_catalog.pg_has_role(r.oid, c.relowner, 'USAGE') AND NOT c.relforcerowsecurity)
            FROM pg_catalog.pg_roles r
            CROSS JOIN pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
            WHERE n.nspname = ? AND c.relkind IN ('r', 'p') AND r.rolcanlogin
                AND pg_catalog.has_schema_privilege(r.oid, n.oid, 'USAGE')""";
    private static final String GRANT_ROLES = """
            SELECT r.rolname FROM pg_catalog.pg_roles r JOIN pg_catalog.pg_namespace n ON n.nspname = ?
            WHERE r.rolcanlogin AND pg_catalog.has_schema_privilege(r.oid, n.oid, 'USAGE')""";
    private static final String GRANT_SEQUENCES = """
            SELECT DISTINCT r.rolname, sn.nspname || '.' || s.relname
            FROM pg_catalog.pg_class c
            JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
            JOIN pg_catalog.pg_attrdef d ON d.adrelid = c.oid
            JOIN pg_catalog.pg_depend dep ON dep.classid = 'pg_catalog.pg_attrdef'::pg_catalog.regclass
                AND dep.objid = d.oid AND dep.refclassid = 'pg_catalog.pg_class'::pg_catalog.regclass
            JOIN pg_catalog.pg_class s ON s.oid = dep.refobjid AND s.relkind = 'S'
            JOIN pg_catalog.pg_namespace sn ON sn.oid = s.relnamespace
            CROSS JOIN pg_catalog.pg_roles r
            WHERE n.nspname = ? AND c.relkind IN ('r', 'p') AND r.rolcanlogin
                AND pg_catalog.has_schema_privilege(r.oid, n.oid, 'USAGE')
                AND pg_catalog.has_sequence_privilege(r.oid, s.oid, 'USAGE')""";
    private static final String TYPE = """
            SELECT 1 FROM pg_catalog.pg_type t JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
            WHERE n.nspname = ? AND t.typname = ?""";

    // [impl -> dsn~intake-refuses-only-what-the-database-certainly-refuses~1]
    @Override
    public boolean schemaExists(final ProviderSession session, final String schema) throws ProviderException {
        return !rows(session, SCHEMA, List.of(schema)).isEmpty();
    }

    @Override
    public boolean mayWrite(final ProviderSession session, final String role, final String schema)
            throws ProviderException {
        return !rows(session, MAY_WRITE, List.of(schema, role, role, role, role, role)).isEmpty();
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public boolean writesThroughGateway(final ProviderSession session, final String login, final RelationName table,
            final Set<String> privileges) throws ProviderException {
        final String schema = table.schema().orElse(null);
        if (schema == null || privileges.isEmpty() || !TABLE_PRIVILEGES.containsAll(privileges)) {
            return false;
        }
        for (final String privilege : privileges) {
            if (rows(session, GATEWAY_WRITER, List.of(schema, table.name(), login, privilege))
                    .isEmpty()) {
                return false;
            }
        }
        return true;
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public boolean changesStructureThroughGateway(final ProviderSession session, final String login,
            final String schema) throws ProviderException {
        final List<List<Object>> member = rows(session, DECLARER, List.of(login, login, schema));
        return !member.isEmpty() && Boolean.TRUE.equals(member.getFirst().getFirst());
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public Optional<SchemaWriters> writers(final ProviderSession session, final String schema, final String declarer,
            final String onlyWriter) throws ProviderException {
        final List<List<Object>> declares = rows(session, DECLARER, List.of(declarer, declarer, schema));
        if (declares.isEmpty()) {
            return Optional.empty();
        }
        final int relations = ((Number) rows(session, RELATIONS, List.of(schema)).getFirst().getFirst()).intValue();
        final Set<String> others = rows(session, OTHER_WRITERS, List.of(schema, onlyWriter, onlyWriter)).stream()
                .map(row -> row.getFirst().toString()).collect(Collectors.toCollection(java.util.TreeSet::new));
        return Optional.of(new SchemaWriters(Boolean.TRUE.equals(declares.getFirst().getFirst()), relations, others));
    }

    // [impl -> dsn~grant-snapshot-as-events~1]
    @Override
    public Optional<SchemaGrants> grants(final ProviderSession session, final String schema) throws ProviderException {
        if (!schemaExists(session, schema)) {
            return Optional.empty();
        }
        final Map<String, List<String>> columns = new LinkedHashMap<>();
        final Map<String, Boolean> rowSecurity = new HashMap<>();
        final Map<String, Map<String, String>> sequences = new HashMap<>();
        for (final List<Object> row : rows(session, GRANT_TABLES, List.of(schema))) {
            final String table = row.get(0).toString();
            columns.computeIfAbsent(table, name -> new ArrayList<>()).add(row.get(1).toString());
            rowSecurity.put(table, Boolean.TRUE.equals(row.get(2)));
            if (row.get(3) != null) {
                sequences.computeIfAbsent(table, name -> new HashMap<>()).put(row.get(1).toString(),
                        row.get(3).toString());
            }
        }
        final Map<String, Map<String, Privileges>> privileges = new HashMap<>();
        for (final String role : rows(session, GRANT_ROLES, List.of(schema)).stream().map(row -> row.getFirst().toString())
                .toList()) {
            privileges.put(role, new HashMap<>());
        }
        for (final List<Object> row : rows(session, GRANT_PRIVILEGES, List.of(schema))) {
            final Privileges held = privileges.computeIfAbsent(row.get(0).toString(), role -> new HashMap<>())
                    .computeIfAbsent(row.get(1).toString(), table -> new Privileges());
            final String column = row.get(2).toString();
            held.add(column, Boolean.TRUE.equals(row.get(3)), Boolean.TRUE.equals(row.get(4)),
                    Boolean.TRUE.equals(row.get(5)));
            held.delete = Boolean.TRUE.equals(row.get(6));
            held.bypass = Boolean.TRUE.equals(row.get(7));
        }
        final Map<String, Set<String>> usable = new HashMap<>();
        for (final List<Object> row : rows(session, GRANT_SEQUENCES, List.of(schema))) {
            usable.computeIfAbsent(row.get(0).toString(), role -> new HashSet<>()).add(row.get(1).toString());
        }
        final List<SchemaGrants.Table> tables = columns.entrySet().stream()
                .map(table -> new SchemaGrants.Table(table.getKey(), table.getValue(),
                        rowSecurity.getOrDefault(table.getKey(), false),
                        sequences.getOrDefault(table.getKey(), Map.of())))
                .toList();
        final Map<String, SchemaGrants.RoleGrants> roles = new HashMap<>();
        privileges.forEach((role, held) -> roles.put(role, new SchemaGrants.RoleGrants(
                held.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().of())),
                usable.getOrDefault(role, Set.of()))));
        return Optional.of(new SchemaGrants(schema, tables, roles));
    }

    /** A role's privileges on one table while its columns are read. */
    private static final class Privileges {
        private final Set<String> select = new HashSet<>();
        private final Set<String> insert = new HashSet<>();
        private final Set<String> update = new HashSet<>();
        private boolean delete;
        private boolean bypass;

        void add(final String column, final boolean selects, final boolean inserts, final boolean updates) {
            if (selects) {
                this.select.add(column);
            }
            if (inserts) {
                this.insert.add(column);
            }
            if (updates) {
                this.update.add(column);
            }
        }

        SchemaGrants.TablePrivileges of() {
            return new SchemaGrants.TablePrivileges(this.select, this.insert, this.update, this.delete, this.bypass);
        }
    }

    @Override
    public Optional<RelationStructure> relation(final ProviderSession session, final String schema, final String name)
            throws ProviderException {
        final List<List<Object>> rows = rows(session, COLUMNS, List.of(schema, name));
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        final Set<String> columns = new HashSet<>();
        final Set<String> composite = new HashSet<>();
        final Map<String, ColumnType> types = new HashMap<>();
        for (final List<Object> row : rows) {
            if (row.getFirst() != null) {
                final String column = row.getFirst().toString();
                columns.add(column);
                if (Boolean.TRUE.equals(row.get(1))) {
                    composite.add(column);
                }
                columnType(row).ifPresent(type -> types.put(column, type));
            }
        }
        return Optional.of(new RelationStructure(schema, name, columns, composite, types));
    }

    @Override
    public List<FunctionArity> functions(final ProviderSession session, final String schema, final String name)
            throws ProviderException {
        return rows(session, FUNCTIONS, List.of(schema, name)).stream()
                .map(row -> new FunctionArity(((Number) row.get(0)).intValue(), ((Number) row.get(1)).intValue(),
                        Boolean.TRUE.equals(row.get(2))))
                .toList();
    }

    @Override
    public boolean typeExists(final ProviderSession session, final String schema, final String name)
            throws ProviderException {
        return !rows(session, TYPE, List.of(schema, name)).isEmpty();
    }

    /** @return the column's type, or empty for a domain over a domain, whose casts the catalog does not list */
    private static Optional<ColumnType> columnType(final List<Object> row) {
        if (row.get(3) == null || "d".equals(String.valueOf(row.get(5)))) {
            return Optional.empty();
        }
        final String name = row.get(3).toString();
        final int modifier = row.get(6) == null ? -1 : ((Number) row.get(6)).intValue();
        final OptionalInt length = List.of("varchar", "bpchar").contains(name) && modifier >= VARIABLE_LENGTH_HEADER
                ? OptionalInt.of(modifier - VARIABLE_LENGTH_HEADER)
                : OptionalInt.empty();
        return Optional.of(new ColumnType(row.get(2).toString(), name, category(String.valueOf(row.get(4))), length));
    }

    private static TypeCategory category(final String category) {
        return switch (category) {
            case "N" -> TypeCategory.NUMERIC;
            case "S" -> TypeCategory.STRING;
            case "B" -> TypeCategory.BOOLEAN;
            case "D", "T" -> TypeCategory.DATETIME;
            default -> TypeCategory.OTHER;
        };
    }

    // [impl -> dsn~intake-refuses-only-what-the-database-certainly-refuses~1]
    @Override
    public Optional<TypeAssignments> assignments(final ProviderSession session) throws ProviderException {
        final Set<TypeAssignments.Cast> casts = rows(session, CASTS, List.of()).stream()
                .map(row -> new TypeAssignments.Cast(row.get(0).toString(), row.get(1).toString()))
                .collect(Collectors.toSet());
        final Set<String> numbers = rows(session, NUMERIC_TYPES, List.of()).stream()
                .map(row -> row.getFirst().toString()).collect(Collectors.toSet());
        return Optional.of(new TypeAssignments(casts, numbers));
    }

    @Override
    public Optional<String> literalRefusal(final ColumnType column, final String literal) {
        return PostgresqlLiteralSyntax.refusal(column, literal);
    }

    private static List<List<Object>> rows(final ProviderSession session, final String sql,
            final List<Object> parameters) throws ProviderException {
        try (ProviderSession.PreparedStatement statement = session.prepare(sql)) {
            if (!(statement.execute(parameters) instanceof StatementResult.Rows(final ResultRows result))) {
                return List.of();
            }
            try (ResultRows rows = result) {
                final List<List<Object>> all = new ArrayList<>();
                List<List<Object>> batch = rows.fetch(FETCH);
                while (!batch.isEmpty()) {
                    all.addAll(batch);
                    batch = rows.fetch(FETCH);
                }
                return all;
            }
        }
    }
}
