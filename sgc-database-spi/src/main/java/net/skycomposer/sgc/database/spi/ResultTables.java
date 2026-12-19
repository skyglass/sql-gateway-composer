package net.skycomposer.sgc.database.spi;

import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;

/**
 * The statements of a database that keep the result of a long read in a table of its own (ADR-144): the gateway runs
 * them on a session of the client's own login, and drops expired tables with the reference's apply login, which owns
 * the schema of the results and reads none of them.
 */
public interface ResultTables {
    /**
     * @param timeout how long each of the session's statements may run
     * @return the statement that limits them
     */
    String timeout(Duration timeout);

    /**
     * @param schema the schema of the results
     * @param table  the result table's name, unquoted
     * @param read   the client's read
     * @return the statement that runs the read and keeps its rows in the table, numbered in the read's order
     */
    String create(String schema, String table, String read);

    /**
     * @param schema the schema of the results
     * @param table  the result table's name
     * @return the query whose rows name the result's columns, in their order, without the gateway's row number
     */
    String columns(String schema, String table);

    /**
     * @param schema the schema of the results
     * @param table  the result table's name
     * @return the query whose one value is the table's size in bytes
     */
    String size(String schema, String table);

    /**
     * @param schema  the schema of the results
     * @param table   the result table's name
     * @param columns the result's columns
     * @param offset  how many rows to skip
     * @param limit   the most rows to answer, empty for all
     * @return the query that answers the rows in the read's order
     */
    String select(String schema, String table, List<String> columns, long offset, OptionalLong limit);

    /**
     * @param schema the schema of the results
     * @param table  the result table's name
     * @return the statement that drops the table, also when it does not exist
     */
    String drop(String schema, String table);
}
