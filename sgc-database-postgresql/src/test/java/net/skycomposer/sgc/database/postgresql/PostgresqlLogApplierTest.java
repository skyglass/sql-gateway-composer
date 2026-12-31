package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.LogApplier.Write;

class PostgresqlLogApplierTest {
    private static final String BACKSLASH = String.valueOf((char) 92);

    // [utest -> dsn~batched-apply-isolates-a-failing-transaction~1]
    @Test
    void writesAParameterAsAnUntypedLiteralThatEscapesItsQuotesAndBackslashes() {
        assertThat(PostgresqlLogApplier.literal("10.50")).isEqualTo("E'10.50'");
        assertThat(PostgresqlLogApplier.literal("O'Brien " + BACKSLASH + " '); DROP TABLE t; --"))
                .isEqualTo("E'O''Brien " + BACKSLASH + BACKSLASH + " ''); DROP TABLE t; --'");
        assertThat(PostgresqlLogApplier.literal(null)).isEqualTo("NULL");
    }

    @Test
    void leavesOutTheSchemasPostgresqlSearchesImplicitlyInFrontOfTheSessionsPath() {
        assertThat(PostgresqlLogApplier.explicitSearchPath("\"pg_catalog\", \"bank\", \"public\""))
                .isEqualTo("\"bank\", \"public\"");
        assertThat(PostgresqlLogApplier.explicitSearchPath("\"pg_temp_3\", \"pg_catalog\", \"bank\""))
                .isEqualTo("\"bank\"");
        assertThat(PostgresqlLogApplier.explicitSearchPath("\"bank\", \"pg_catalog\"")).isEqualTo("\"bank\", \"pg_catalog\"");
        assertThat(PostgresqlLogApplier.explicitSearchPath("\"pg_catalog\"")).isEmpty();
        assertThat(PostgresqlLogApplier.explicitSearchPath("\"pg_catalogue\", \"bank\"")).isEqualTo("\"pg_catalogue\", \"bank\"");
    }

    @Test
    void keepsTheWritesOfADeadLetterAsJson() {
        final String control = String.valueOf((char) 1);
        assertThat(PostgresqlLogApplier.json(List.of(
                new Write("INSERT INTO t VALUES ($1, $2)", Arrays.asList("say \"hi\"\n" + BACKSLASH, null)),
                new Write("DELETE FROM t", List.of(control)))))
                .isEqualTo("[{\"sql\":\"INSERT INTO t VALUES ($1, $2)\",\"parameters\":[\"say " + BACKSLASH
                        + "\"hi" + BACKSLASH + "\"" + BACKSLASH + "n" + BACKSLASH + BACKSLASH + "\",null]},"
                        + "{\"sql\":\"DELETE FROM t\",\"parameters\":[\"" + BACKSLASH + "u0001\"]}]");
    }
}
