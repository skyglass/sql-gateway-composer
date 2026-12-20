package net.skycomposer.sgc.database.spi;

import java.util.List;

/**
 * The gateway's answer to a statement, which the plugin writes in the database's protocol: to one of its own statements
 * (ADR-66) a completed command, rows, or a refusal with its SQLSTATE; to a client's statement a refusal, a deferral
 * until it runs, or the acceptance of a write the gateway took without the database (ADR-149).
 */
public sealed interface GatewayAnswer {
    /**
     * A completed command without rows.
     *
     * @param commandTag the command's tag, such as {@code CREATE GATEWAY SCHEMA}
     * @param warning    a warning with the gateway's warning code, which the client gets as a notice; empty for none
     */
    record Completed(String commandTag, String warning) implements GatewayAnswer {
        /** Refuses a completion without its tag or warning. */
        public Completed {
            java.util.Objects.requireNonNull(commandTag, "commandTag");
            java.util.Objects.requireNonNull(warning, "warning");
        }

        /** @param commandTag the command's tag, without a warning */
        public Completed(final String commandTag) {
            this(commandTag, "");
        }
    }

    /**
     * Rows of text values, in the order of their columns.
     *
     * @param columns    the columns' names
     * @param rows       the rows, each with one value per column, {@code null} for none
     * @param commandTag the command's tag, such as {@code SHOW}
     */
    record Rows(List<String> columns, List<List<String>> rows, String commandTag) implements GatewayAnswer {
        /**
         * @param columns    the columns' names
         * @param rows       the rows
         * @param commandTag the command's tag
         */
        public Rows {
            columns = List.copyOf(columns);
            rows = List.copyOf(rows);
        }
    }

    /**
     * A refused statement, which the client sees as the database's error.
     *
     * @param sqlState the SQLSTATE
     * @param message  the message with the gateway's error code and mitigation
     */
    record Refused(String sqlState, String message) implements GatewayAnswer {
    }

    /**
     * A statement the gateway answers when it runs (ADR-149): the plugin holds it from the database and asks again with
     * {@link ClientStatement#bound}, after the answers before it.
     */
    record Deferred() implements GatewayAnswer {
    }

    /**
     * A write the gateway took without the database (ADR-149).
     *
     * @param commandTag the command's tag, with 0 rows, such as {@code INSERT 0 0}
     * @param warning    the warning with the gateway's warning code, which the client gets as a notice; empty for a
     *                   write the gateway holds until its transaction ends, whose warning comes with the end
     */
    record Accepted(String commandTag, String warning) implements GatewayAnswer {
    }

    /**
     * The end of a transaction that held asynchronous writes (ADR-149): the plugin ends the database's transaction with
     * {@code statement} on the client's session, whose answer the client does not see unless it is an error, and then
     * answers {@code answer}.
     *
     * @param statement {@code COMMIT} or {@code ROLLBACK}
     * @param answer    the answer to the client's statement
     */
    record EndsTransaction(String statement, GatewayAnswer answer) implements GatewayAnswer {
    }
}
