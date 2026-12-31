package net.skycomposer.sgc.database.postgresql;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

class PostgresqlParameterMarkersTest {
    // [utest -> dsn~database-neutral-protocol-over-websocket~1]
    @Test
    void numbersTheMarkersOutsideStringsIdentifiersAndComments() {
        final Map<String, String> numbered = Map.ofEntries(
                Map.entry("INSERT INTO bank.transfers (id, amount) VALUES (?, ?)", "INSERT INTO bank.transfers (id, amount) VALUES ($1, $2)"),
                Map.entry("SELECT '?', ? FROM t", "SELECT '?', $1 FROM t"),
                Map.entry("SELECT 'it''s ?', ?", "SELECT 'it''s ?', $1"),
                Map.entry("SELECT E'\\' ?', ?", "SELECT E'\\' ?', $1"),
                Map.entry("SELECT \"a?\" FROM t WHERE x = ?", "SELECT \"a?\" FROM t WHERE x = $1"),
                Map.entry("SELECT ? -- why?\n, ?", "SELECT $1 -- why?\n, $2"),
                Map.entry("SELECT /* a /* nested? */ ? */ ?", "SELECT /* a /* nested? */ ? */ $1"),
                Map.entry("SELECT $tag$ ? $tag$, ?", "SELECT $tag$ ? $tag$, $1"),
                Map.entry("SELECT $$ ? $$, ?", "SELECT $$ ? $$, $1"),
                Map.entry("SELECT doc ?? 'key' FROM t WHERE id = ?", "SELECT doc ? 'key' FROM t WHERE id = $1"),
                Map.entry("SELECT a$1 FROM t WHERE b = ?", "SELECT a$1 FROM t WHERE b = $1"),
                Map.entry("SELECT 'open ?", "SELECT 'open ?"),
                Map.entry("SELECT 1", "SELECT 1"));
        numbered.forEach((sql, expected) -> assertThat(PostgresqlParameterMarkers.numbered(sql)).as(sql)
                .isEqualTo(expected));
    }
}
