package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;

import org.junit.jupiter.api.Test;

// [utest -> dsn~asynchronous-queries-with-expiring-results~1]
class PostgresqlResultTablesTest {
    private final PostgresqlResultTables tables = new PostgresqlResultTables();

    @Test
    void keepsTheReadsRowsNumberedInItsOrderInAnUnloggedTableOfTheResultsSchema() {
        assertThat(this.tables.timeout(Duration.ofSeconds(90))).isEqualTo("SET statement_timeout = 90000");
        assertThat(this.tables.create("sgc_results", "q_1", "SELECT id FROM transfers.transfer -- a comment"))
                .isEqualTo("CREATE UNLOGGED TABLE \"sgc_results\".\"q_1\" AS SELECT row_number() OVER () AS sgc_row, "
                        + "sgc_read.* FROM (SELECT id FROM transfers.transfer -- a comment\n) sgc_read");
        assertThat(this.tables.columns("sgc_results", "q_1")).contains("E'\"sgc_results\".\"q_1\"'::regclass")
                .contains("attname <> 'sgc_row'").endsWith("ORDER BY attnum");
        assertThat(this.tables.size("sgc_results", "q_1"))
                .isEqualTo("SELECT pg_catalog.pg_total_relation_size(E'\"sgc_results\".\"q_1\"'::regclass)");
        assertThat(this.tables.drop("sgc_results", "q_1")).isEqualTo("DROP TABLE IF EXISTS \"sgc_results\".\"q_1\"");
    }

    @Test
    void selectsAPageInTheReadsOrderWithOrWithoutALimit() {
        assertThat(this.tables.select("sgc_results", "q_1", List.of("id", "Amount"), 800, OptionalLong.of(400)))
                .isEqualTo("SELECT \"id\", \"Amount\" FROM \"sgc_results\".\"q_1\" ORDER BY sgc_row LIMIT 400 OFFSET 800");
        assertThat(this.tables.select("sgc_results", "q_1", List.of("id"), 0, OptionalLong.empty()))
                .isEqualTo("SELECT \"id\" FROM \"sgc_results\".\"q_1\" ORDER BY sgc_row OFFSET 0");
    }
}
