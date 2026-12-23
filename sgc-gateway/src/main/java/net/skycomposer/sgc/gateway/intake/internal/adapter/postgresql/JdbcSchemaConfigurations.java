package net.skycomposer.sgc.gateway.intake.internal.adapter.postgresql;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.gateway.BufferedRegistrations;
import net.skycomposer.sgc.gateway.intake.application.port.SchemaConfigurations;
import net.skycomposer.sgc.gateway.intake.domain.DatabaseState;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaDeclaration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;

/**
 * The schema configurations in the table {@code sgc_gateway_schema} of the configuration database, with every change
 * in {@code sgc_gateway_schema_audit}; plain tables until phase 3 moves them onto the schema-declaration aggregate
 * (ADR-77, ADR-173).
 */
@SecondaryAdapter
@Component
class JdbcSchemaConfigurations implements SchemaConfigurations, BufferedRegistrations {
    private static final String SAVE = """
            WITH before AS (
                SELECT mode, reference FROM sgc.sgc_gateway_schema WHERE schema_name = :schema FOR UPDATE
            ), saved AS (
                INSERT INTO sgc.sgc_gateway_schema (schema_name, mode, reference, declared_by, declared_at)
                VALUES (:schema, :mode, :reference, :changedBy, now())
                ON CONFLICT (schema_name) DO UPDATE SET mode = excluded.mode, reference = excluded.reference,
                    declared_by = excluded.declared_by, declared_at = excluded.declared_at
            )
            INSERT INTO sgc.sgc_gateway_schema_audit
                (schema_name, changed_by, changed_at, mode_before, reference_before, mode_after, reference_after)
            SELECT :schema, :changedBy, now(), (SELECT mode FROM before), (SELECT reference FROM before), :mode,
                :reference
            """;

    private static final String DECLARE = """
            WITH declared AS (
                INSERT INTO sgc.sgc_gateway_schema (schema_name, mode, reference, declared_by, declared_at)
                VALUES (:schema, :mode, :reference, :declaredBy, now())
                ON CONFLICT (schema_name) DO NOTHING
                RETURNING schema_name
            )
            INSERT INTO sgc.sgc_gateway_schema_audit
                (schema_name, changed_by, changed_at, mode_before, reference_before, mode_after, reference_after)
            SELECT schema_name, :declaredBy, now(), NULL, NULL, :mode, :reference FROM declared
            """;
    private static final String REMOVE_PASS_THROUGH = """
            WITH removed AS (
                DELETE FROM sgc.sgc_gateway_schema WHERE mode = 'PASS_THROUGH' RETURNING schema_name, mode, reference
            )
            INSERT INTO sgc.sgc_gateway_schema_audit
                (schema_name, changed_by, changed_at, mode_before, reference_before, mode_after, reference_after)
            SELECT schema_name, :removedBy, now(), mode, reference, NULL, NULL FROM removed
            """;

    private static final String END_REGISTRATION = """
            WITH ended AS (
                DELETE FROM sgc.sgc_gateway_schema
                WHERE schema_name = :schema AND reference = :reference AND mode = 'BUFFERED'
                RETURNING schema_name, mode, reference
            )
            INSERT INTO sgc.sgc_gateway_schema_audit
                (schema_name, changed_by, changed_at, mode_before, reference_before, mode_after, reference_after)
            SELECT schema_name, :endedBy, now(), mode, reference, NULL, NULL FROM ended
            """;

    private static final String DECLARE_EXCLUSIVE = """
            WITH declared AS (
                INSERT INTO sgc.sgc_gateway_schema
                    (schema_name, mode, reference, declared_by, declared_at, structure_version, log_identity)
                VALUES (:schema, 'EXCLUSIVE_REPLICABLE', :reference, :declaredBy, now(), 0, gen_random_uuid()::text)
                ON CONFLICT (schema_name) DO NOTHING
                RETURNING schema_name
            ), databases AS (
                INSERT INTO sgc.sgc_gateway_schema_database (schema_name, database, position, state, changed_at)
                SELECT declared.schema_name, named.database, named.position, named.state, now()
                FROM declared, unnest(string_to_array(:databases, chr(31)), string_to_array(:states, chr(31)))
                    WITH ORDINALITY AS named(database, state, position)
            )
            INSERT INTO sgc.sgc_gateway_schema_audit
                (schema_name, changed_by, changed_at, mode_before, reference_before, mode_after, reference_after)
            SELECT schema_name, :declaredBy, now(), NULL, NULL, 'EXCLUSIVE_REPLICABLE', :reference FROM declared
            """;
    private static final String END_EXCLUSIVE = """
            WITH ended AS (
                DELETE FROM sgc.sgc_gateway_schema WHERE schema_name = :schema AND mode = 'EXCLUSIVE_REPLICABLE'
                RETURNING schema_name, mode, reference
            )
            INSERT INTO sgc.sgc_gateway_schema_audit
                (schema_name, changed_by, changed_at, mode_before, reference_before, mode_after, reference_after)
            SELECT schema_name, :endedBy, now(), mode, reference, NULL, NULL FROM ended
            """;
    private static final String SEPARATOR = String.valueOf((char) 31);

    private static final String SCHEMA = "schema";
    private static final String SCHEMA_NAME = "schema_name";
    private static final String MODE = "mode";
    private static final String REFERENCE = "reference";

    private final JdbcClient jdbc;
    private final SchemaConfigurationSnapshot snapshot;

    /**
     * @param jdbc            the configuration database
     * @param refreshInterval how long routing uses one read of every schema's configuration
     */
    JdbcSchemaConfigurations(final JdbcClient jdbc,
            @Value("${sgc.gateway.schema-configurations.refresh-interval:5s}") final Duration refreshInterval) {
        this.jdbc = jdbc;
        this.snapshot = new SchemaConfigurationSnapshot(this::readAll, refreshInterval, System::nanoTime);
    }

    @Override
    public Map<String, SchemaConfiguration> find(final Set<String> schemas) {
        return this.snapshot.find(schemas);
    }

    private Map<String, SchemaConfiguration> readAll() {
        return this.jdbc.sql("SELECT schema_name, mode, reference, log_identity FROM sgc.sgc_gateway_schema "
                + "WHERE mode <> 'PASS_THROUGH'")
                .query((row, number) -> configuration(row))
                .list().stream().collect(Collectors.toMap(SchemaConfiguration::schema, Function.identity()));
    }

    @Override
    public void save(final SchemaConfiguration configuration, final String changedBy) {
        try {
            this.jdbc.sql(SAVE).param(SCHEMA, configuration.schema()).param(MODE, configuration.mode().name())
                    .param(REFERENCE, configuration.reference()).param("changedBy", changedBy).update();
        } finally {
            this.snapshot.changed();
        }
    }

    @Override
    public boolean declare(final SchemaConfiguration configuration, final String declaredBy) {
        try {
            return this.jdbc.sql(DECLARE).param(SCHEMA, configuration.schema())
                    .param(MODE, configuration.mode().name()).param(REFERENCE, configuration.reference())
                    .param("declaredBy", declaredBy).update() == 1;
        } finally {
            this.snapshot.changed();
        }
    }

    // [impl -> dsn~schemas-declared-only-with-sql~1]
    @Override
    public int removePassThroughDeclarations(final String removedBy) {
        try {
            return this.jdbc.sql(REMOVE_PASS_THROUGH).param("removedBy", removedBy).update();
        } finally {
            this.snapshot.changed();
        }
    }

    @Override
    public Map<String, Set<String>> registered() {
        return this.snapshot.all().values().stream().filter(configuration -> configuration.mode() == SchemaMode.BUFFERED)
                .collect(Collectors.groupingBy(SchemaConfiguration::reference,
                        Collectors.mapping(SchemaConfiguration::schema, Collectors.toUnmodifiableSet())));
    }

    // [impl -> dsn~buffered-asynchronous-writes~1]
    @Override
    public boolean end(final String reference, final String schema, final String endedBy) {
        try {
            return this.jdbc.sql(END_REGISTRATION).param(SCHEMA, schema).param(REFERENCE, reference)
                    .param("endedBy", endedBy).update() == 1;
        } finally {
            this.snapshot.changed();
        }
    }

    @Override
    public List<SchemaDeclaration> all() {
        final Map<String, Map<String, DatabaseState>> databases = new HashMap<>();
        this.jdbc.sql("SELECT schema_name, database, state FROM sgc.sgc_gateway_schema_database "
                + "ORDER BY schema_name, position")
                .query(row -> {
                    databases.computeIfAbsent(row.getString(SCHEMA_NAME), schema -> new LinkedHashMap<>())
                            .put(row.getString("database"), DatabaseState.valueOf(row.getString("state")));
                });
        return this.jdbc.sql("SELECT schema_name, mode, reference, log_identity, declared_by, declared_at "
                + "FROM sgc.sgc_gateway_schema "
                + "ORDER BY schema_name")
                .query((row, number) -> new SchemaDeclaration(configuration(row),
                        row.getString("declared_by"), row.getTimestamp("declared_at").toInstant(),
                        databases.getOrDefault(row.getString(SCHEMA_NAME), Map.of())))
                .list();
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public boolean declareExclusive(final SchemaConfiguration configuration, final String declaredBy,
            final Map<String, DatabaseState> databases) {
        try {
            return this.jdbc.sql(DECLARE_EXCLUSIVE).param(SCHEMA, configuration.schema())
                    .param(REFERENCE, configuration.reference()).param("declaredBy", declaredBy)
                    .param("databases", String.join(SEPARATOR, databases.keySet()))
                    .param("states", String.join(SEPARATOR, databases.values().stream().map(Enum::name).toList()))
                    .update() == 1;
        } finally {
            this.snapshot.changed();
        }
    }

    @Override
    public boolean endExclusive(final String schema, final String endedBy) {
        try {
            return this.jdbc.sql(END_EXCLUSIVE).param(SCHEMA, schema).param("endedBy", endedBy).update() == 1;
        } finally {
            this.snapshot.changed();
        }
    }

    @Override
    public void changeState(final String schema, final String database, final DatabaseState state) {
        this.jdbc.sql("UPDATE sgc.sgc_gateway_schema_database SET state = :state, changed_at = now() "
                + "WHERE schema_name = :schema AND database = :database")
                .param("state", state.name()).param(SCHEMA, schema).param("database", database).update();
    }

    private static SchemaConfiguration configuration(final java.sql.ResultSet row) throws java.sql.SQLException {
        return new SchemaConfiguration(row.getString(SCHEMA_NAME), SchemaMode.valueOf(row.getString(MODE)),
                row.getString(REFERENCE), java.util.Optional.ofNullable(row.getString("log_identity")));
    }
}
