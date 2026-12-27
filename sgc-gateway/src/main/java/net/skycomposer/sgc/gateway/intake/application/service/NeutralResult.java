package net.skycomposer.sgc.gateway.intake.application.service;

import java.util.List;
import java.util.OptionalLong;

import net.skycomposer.sgc.database.spi.ResultColumn;

/** What a statement of the gateway's WebSocket protocol answers (ADR-152). */
public sealed interface NeutralResult {
    /**
     * A result's columns and one chunk of its rows.
     *
     * @param handle  the handle by which the client fetches the rest, {@code 0} when nothing is left
     * @param columns the result's columns
     * @param rows    the chunk's rows, in order
     * @param more     whether rows are left to fetch
     * @param boundary the read boundary of a routed read: the applied position of the database that answered it
     */
    record ResultSet(int handle, List<ResultColumn> columns, List<List<Object>> rows, boolean more,
            OptionalLong boundary) implements NeutralResult {
        /** Keeps the columns and rows unchangeable. */
        public ResultSet {
            columns = List.copyOf(columns);
            rows = List.copyOf(rows);
        }

        /**
         * @param handle  the handle by which the client fetches the rest, {@code 0} when nothing is left
         * @param columns the result's columns
         * @param rows    the chunk's rows, in order
         * @param more    whether rows are left to fetch
         */
        public ResultSet(final int handle, final List<ResultColumn> columns, final List<List<Object>> rows,
                final boolean more) {
            this(handle, columns, rows, more, OptionalLong.empty());
        }

        /**
         * @param readBoundary the read boundary of the routed read
         * @return this chunk with its read boundary
         */
        public ResultSet bounded(final long readBoundary) {
            return new ResultSet(this.handle, this.columns, this.rows, this.more, OptionalLong.of(readBoundary));
        }
    }

    /** @param count the rows a statement changed */
    record RowCount(long count) implements NeutralResult {
    }

    /** @param counts the rows each statement of a batch changed, in order */
    record RowCounts(List<Long> counts) implements NeutralResult {
        /** Keeps the counts unchangeable. */
        public RowCounts {
            counts = List.copyOf(counts);
        }
    }
}
