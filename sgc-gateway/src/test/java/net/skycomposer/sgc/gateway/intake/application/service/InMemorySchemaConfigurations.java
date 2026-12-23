package net.skycomposer.sgc.gateway.intake.application.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import net.skycomposer.sgc.gateway.intake.application.port.SchemaConfigurations;
import net.skycomposer.sgc.gateway.intake.domain.DatabaseState;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaDeclaration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;

/** The schemas' configurations of the use cases' unit tests, in memory, with the lookups they made. */
class InMemorySchemaConfigurations implements SchemaConfigurations {
    final Map<String, SchemaDeclaration> stored = new TreeMap<>();
    final List<Set<String>> lookedUp = new ArrayList<>();
    final List<String> audit = new ArrayList<>();

    InMemorySchemaConfigurations(final SchemaConfiguration... configurations) {
        for (final SchemaConfiguration configuration : configurations) {
            save(configuration, "dba");
        }
    }

    @Override
    public Map<String, SchemaConfiguration> find(final Set<String> schemas) {
        this.lookedUp.add(schemas);
        final Map<String, SchemaConfiguration> found = new HashMap<>();
        this.stored.forEach((schema, declaration) -> {
            if (schemas.contains(schema)) {
                found.put(schema, declaration.configuration());
            }
        });
        return found;
    }

    @Override
    public void save(final SchemaConfiguration configuration, final String changedBy) {
        this.stored.put(configuration.schema(), new SchemaDeclaration(configuration, changedBy, Instant.EPOCH));
    }

    @Override
    public boolean declare(final SchemaConfiguration configuration, final String declaredBy) {
        if (this.stored.containsKey(configuration.schema())) {
            return false;
        }
        save(configuration, declaredBy);
        this.audit.add(declaredBy + " declared " + configuration.schema());
        return true;
    }

    @Override
    public int removePassThroughDeclarations(final String removedBy) {
        final List<String> removed = this.stored.values().stream()
                .filter(declaration -> declaration.configuration().mode() == SchemaMode.PASS_THROUGH)
                .map(declaration -> declaration.configuration().schema()).toList();
        removed.forEach(schema -> {
            this.stored.remove(schema);
            this.audit.add(removedBy + " removed " + schema);
        });
        return removed.size();
    }

    @Override
    public List<SchemaDeclaration> all() {
        return List.copyOf(this.stored.values());
    }

    @Override
    public boolean declareExclusive(final SchemaConfiguration configuration, final String declaredBy,
            final Map<String, DatabaseState> databases) {
        if (this.stored.containsKey(configuration.schema())) {
            return false;
        }
        this.stored.put(configuration.schema(), new SchemaDeclaration(new SchemaConfiguration(configuration.schema(),
                configuration.mode(), configuration.reference(),
                java.util.Optional.of("log-" + configuration.schema() + "-" + this.audit.size())), declaredBy,
                Instant.EPOCH, databases));
        this.audit.add(declaredBy + " declared " + configuration.schema());
        return true;
    }

    @Override
    public boolean endExclusive(final String schema, final String endedBy) {
        final SchemaDeclaration removed = this.stored.get(schema);
        if (removed == null || removed.configuration().mode() != SchemaMode.EXCLUSIVE_REPLICABLE) {
            return false;
        }
        this.stored.remove(schema);
        this.audit.add(endedBy + " ended " + schema);
        return true;
    }

    @Override
    public void changeState(final String schema, final String database, final DatabaseState state) {
        final SchemaDeclaration declared = this.stored.get(schema);
        final Map<String, DatabaseState> databases = new java.util.LinkedHashMap<>(declared.databases());
        databases.put(database, state);
        this.stored.put(schema, new SchemaDeclaration(declared.configuration(), declared.declaredBy(),
                declared.declaredAt(), databases));
    }
}
