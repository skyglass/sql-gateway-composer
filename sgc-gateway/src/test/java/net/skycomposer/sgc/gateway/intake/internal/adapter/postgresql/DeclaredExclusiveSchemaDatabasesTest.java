package net.skycomposer.sgc.gateway.intake.internal.adapter.postgresql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.gateway.intake.application.port.SchemaConfigurations;
import net.skycomposer.sgc.gateway.intake.domain.DatabaseState;
import net.skycomposer.sgc.gateway.intake.domain.SchemaConfiguration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaDeclaration;
import net.skycomposer.sgc.gateway.intake.domain.SchemaMode;

class DeclaredExclusiveSchemaDatabasesTest {

    // [utest -> dsn~exclusive-replicable-virtual-schemas~1]
    @Test
    void namesTheDatabasesOfEachExclusiveSchemaWithItsReferenceFirst() {
        final Map<String, DatabaseState> databases = new LinkedHashMap<>();
        databases.put("rewind-bank-copy", DatabaseState.READY);
        databases.put("rewind-bank", DatabaseState.READY);
        databases.put("rewind-bank-audit", DatabaseState.UNREACHABLE);
        final SchemaConfigurations configurations = mock(SchemaConfigurations.class);
        when(configurations.all()).thenReturn(List.of(
                new SchemaDeclaration(new SchemaConfiguration("bank", SchemaMode.EXCLUSIVE_REPLICABLE, "rewind-bank"),
                        "Dana", Instant.EPOCH, databases),
                new SchemaDeclaration(new SchemaConfiguration("card_feed", SchemaMode.BUFFERED, "rewind-bank"), "Dana",
                        Instant.EPOCH)));

        assertThat(new DeclaredExclusiveSchemaDatabases(configurations).databases()).containsOnlyKeys("bank")
                .containsEntry("bank", List.of("rewind-bank", "rewind-bank-copy", "rewind-bank-audit"));
    }
}
