package net.skycomposer.sgc.gateway.intake.domain;

import java.util.Objects;
import java.util.OptionalLong;

import org.jmolecules.ddd.annotation.ValueObject;

/** One of the gateway's own statements, recognized by its grammar and never sent to the database (ADR-66). */
public sealed interface GatewayStatement {
    /** The name of a long read's query ID, which every statement about one read needs. */
    String QUERY_ID = "queryId";

    /**
     * A removed declaration statement, {@code CREATE GATEWAY SCHEMA} or {@code DROP GATEWAY SCHEMA}: a schema needs no
     * declaration, so it is recognized only to be refused (ADR-173).
     *
     * @param statement the removed statement's keywords, such as {@code CREATE GATEWAY SCHEMA}
     */
    @ValueObject
    record Removed(String statement) implements GatewayStatement {
        /** Refuses a removed statement without its keywords. */
        public Removed {
            Objects.requireNonNull(statement, "statement");
        }
    }

    /**
     * {@code CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA <schema> USING POSTGRESQL AT <reference> [, <subscriber> ...]}
     * (ADR-154).
     *
     * @param schema    the schema
     * @param databases the databases it names, the reference first, in the statement's order
     * @param option    an option of a later issue the statement carries, such as {@code WITH TRANSACTION_LOG}; empty
     *                  for none
     */
    @ValueObject
    record DeclareExclusive(String schema, java.util.List<String> databases, java.util.Optional<String> option)
            implements GatewayStatement {
        /** Validates the statement and copies its databases. */
        public DeclareExclusive {
            Objects.requireNonNull(schema, "schema");
            databases = java.util.List.copyOf(databases);
            Objects.requireNonNull(option, "option");
        }
    }

    /**
     * {@code DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA <schema>}.
     *
     * @param schema the schema
     */
    @ValueObject
    record EndExclusive(String schema) implements GatewayStatement {
        /** Validates the statement. */
        public EndExclusive {
            Objects.requireNonNull(schema, "schema");
        }
    }

    /**
     * A write sent with the leading marker {@code /* sgc: preview *}{@code /}, which the gateway answers with how it would
     * take the write, and neither runs nor keeps (ADR-214).
     *
     * @param write the write, without the marker
     */
    @ValueObject
    record Preview(String write) implements GatewayStatement {
        /** Validates the statement. */
        public Preview {
            Objects.requireNonNull(write, "write");
        }
    }

    /** {@code SHOW GATEWAY SCHEMAS}. */
    @ValueObject
    record ListDeclarations() implements GatewayStatement {
    }

    /**
     * {@code SHOW GATEWAY OUTCOME '<transaction ID or idempotency key>' [WAIT '<interval>']}.
     *
     * @param asked   the transaction ID or idempotency key
     * @param waitFor the wait, as the client wrote it; empty for none
     */
    @ValueObject
    record ShowOutcome(String asked, java.util.Optional<String> waitFor) implements GatewayStatement {
        /** Validates the statement. */
        public ShowOutcome {
            Objects.requireNonNull(asked, "asked");
            Objects.requireNonNull(waitFor, "waitFor");
        }
    }

    /**
     * {@code RETRY GATEWAY DEAD LETTER '<transaction ID>'}: appends a dead letter's writes as a new transaction of its
     * schema's log.
     *
     * @param transactionId the dead letter's transaction ID
     */
    @ValueObject
    record RetryDeadLetter(String transactionId) implements GatewayStatement {
        /** Validates the statement. */
        public RetryDeadLetter {
            Objects.requireNonNull(transactionId, "transactionId");
        }
    }

    /**
     * {@code SELECT sgc.submit_query('<read>', '<idempotency key>')} (ADR-144).
     *
     * @param read the client's read
     * @param key  the idempotency key, which a resend repeats
     */
    @ValueObject
    record SubmitQuery(String read, String key) implements GatewayStatement {
        /** Validates the statement. */
        public SubmitQuery {
            Objects.requireNonNull(read, "read");
            Objects.requireNonNull(key, "key");
        }
    }

    /**
     * {@code SELECT * FROM sgc.query_status('<query ID>')}.
     *
     * @param queryId the query ID
     */
    @ValueObject
    record ShowQueryStatus(String queryId) implements GatewayStatement {
        /** Validates the statement. */
        public ShowQueryStatus {
            Objects.requireNonNull(queryId, QUERY_ID);
        }
    }

    /**
     * {@code SELECT * FROM sgc.query_result('<query ID>') [LIMIT <n>] [OFFSET <n>]}.
     *
     * @param queryId the query ID
     * @param offset  how many rows to skip
     * @param limit   the most rows to answer, empty for all
     */
    @ValueObject
    record FetchQueryResult(String queryId, long offset, OptionalLong limit) implements GatewayStatement {
        /** Validates the statement. */
        public FetchQueryResult {
            Objects.requireNonNull(queryId, QUERY_ID);
            Objects.requireNonNull(limit, "limit");
        }
    }

    /**
     * {@code SELECT sgc.cancel_query('<query ID>')}.
     *
     * @param queryId the query ID
     */
    @ValueObject
    record CancelQuery(String queryId) implements GatewayStatement {
        /** Validates the statement. */
        public CancelQuery {
            Objects.requireNonNull(queryId, QUERY_ID);
        }
    }
}
