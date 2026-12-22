package net.skycomposer.sgc.gateway.intake.internal.adapter.postgresql;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.jmolecules.architecture.hexagonal.SecondaryAdapter;
import org.springframework.stereotype.Component;

import net.skycomposer.sgc.gateway.ExclusiveSchemaDatabases;
import net.skycomposer.sgc.gateway.intake.application.port.SchemaConfigurations;
import net.skycomposer.sgc.gateway.intake.domain.SchemaDeclaration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;

/** Reads the databases of each exclusive replicable virtual schema from its declaration in the configuration tables. */
@SecondaryAdapter
@Component
class DeclaredExclusiveSchemaDatabases implements ExclusiveSchemaDatabases {
    private final SchemaConfigurations configurations;

    DeclaredExclusiveSchemaDatabases(final SchemaConfigurations configurations) {
        this.configurations = configurations;
    }

    // [impl -> dsn~exclusive-replicable-virtual-schemas~1]
    @Override
    public Map<String, List<String>> databases() {
        final Map<String, List<String>> databases = new TreeMap<>();
        for (final SchemaDeclaration declaration : this.configurations.all()) {
            if (declaration.configuration().mode() == SchemaMode.EXCLUSIVE_REPLICABLE) {
                final String reference = declaration.configuration().reference();
                final List<String> ordered = new ArrayList<>(List.of(reference));
                declaration.databases().keySet().stream().filter(database -> !database.equals(reference))
                        .forEach(ordered::add);
                databases.put(declaration.configuration().schema(), List.copyOf(ordered));
            }
        }
        return databases;
    }
}
