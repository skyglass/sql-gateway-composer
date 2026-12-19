package net.skycomposer.sgc.database.postgresql;

import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import java.util.stream.Collectors;

import net.skycomposer.sgc.database.spi.ResultTables;

/**
 * Keeps the result of a long read in an unlogged table of the schema of the results, owned by the client's login,
 * with the gateway's row number {@code sgc_row} in the read's order (ADR-144).
 */
final class PostgresqlResultTables implements ResultTables {
    /** The gateway's row number. */
    static final String ROW = "sgc_row";

    @Override
    public String timeout(final Duration timeout) {
        return "SET statement_timeout = " + timeout.toMillis();
    }

    @Override
    public String create(final String schema, final String table, final String read) {
        return "CREATE UNLOGGED TABLE " + qualified(schema, table) + " AS SELECT row_number() OVER () AS " + ROW
                + ", sgc_read.* FROM (" + read + "\n) sgc_read";
    }

    @Override
    public String columns(final String schema, final String table) {
        return "SELECT attname FROM pg_catalog.pg_attribute WHERE attrelid = "
                + PostgresqlSessionRelay.literal(qualified(schema, table)) + "::regclass AND attnum > 0 AND NOT attisdropped"
                + " AND attname <> '" + ROW + "' ORDER BY attnum";
    }

    @Override
    public String size(final String schema, final String table) {
        return "SELECT pg_catalog.pg_total_relation_size(" + PostgresqlSessionRelay.literal(qualified(schema, table))
                + "::regclass)";
    }

    @Override
    public String select(final String schema, final String table, final List<String> columns, final long offset, final OptionalLong limit) {
        return "SELECT " + columns.stream().map(PostgresqlSessionRelay::identifier).collect(Collectors.joining(", "))
                + " FROM " + qualified(schema, table) + " ORDER BY " + ROW
                + (limit.isPresent() ? " LIMIT " + limit.getAsLong() : "") + " OFFSET " + offset;
    }

    @Override
    public String drop(final String schema, final String table) {
        return "DROP TABLE IF EXISTS " + qualified(schema, table);
    }

    private static String qualified(final String schema, final String table) {
        return PostgresqlSessionRelay.identifier(schema) + "." + PostgresqlSessionRelay.identifier(table);
    }
}
