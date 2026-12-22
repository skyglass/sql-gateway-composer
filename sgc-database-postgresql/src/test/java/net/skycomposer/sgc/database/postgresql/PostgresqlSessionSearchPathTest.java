package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.skycomposer.sgc.database.spi.SessionSearchPath;

class PostgresqlSessionSearchPathTest {

    @Test
    void readsTheSchemaAndTheWholeSearchPath() {
        final SessionSearchPath path = PostgresqlSessionRelay.searchPath(List.of("public", "pg_temp_3,pg_catalog,public"));
        assertThat(path.schema()).isEqualTo("public");
        assertThat(path.schemas()).containsExactly("pg_temp_3", "pg_catalog", "public");
        assertThat(path.temporary()).isTrue();
    }

    @Test
    void aSessionWithoutAnExistingSchemaOrWithoutAPathKeepsWhatItKnows() {
        assertThat(PostgresqlSessionRelay.searchPath(Arrays.asList(null, "pg_catalog")))
                .isEqualTo(new SessionSearchPath("", List.of("pg_catalog")));
        assertThat(PostgresqlSessionRelay.searchPath(List.of("accounts"))).isEqualTo(SessionSearchPath.of("accounts"));
        assertThat(PostgresqlSessionRelay.searchPath(List.of())).isEqualTo(SessionSearchPath.of(""));
    }
}
