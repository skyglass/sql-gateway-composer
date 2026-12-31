Feature: exclusive-write-submitter
  Every write and structure change into an exclusive replicable virtual schema is committed to the schema's transaction log first, and the client is answered from its outcome, or, when it asks, once the log holds it.

  Background:
    Given Dana declared the empty schema "bank" exclusive replicable on "rewind-bank" and "rewind-bank-copy", as the user guide shows
    And Dana created table "bank.transfers" with the columns "id uuid primary key, amount numeric, booked_at timestamptz" through the gateway
    And on both databases role "bank_writer" holds INSERT, UPDATE, and SELECT on "bank.transfers", and teller is its member without its privileges
    And teller is logged in through the gateway on database "rewind-bank"

  @id:scn~statement-intake.exclusive-write-submitter-answers-a-write-from-its-outcome~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario: Answer a write once the reference applied it, with the same row on every database
    When teller writes "INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), 10, now())"
    Then teller is answered "INSERT 0 1" after "rewind-bank" applied the write
    And the schema's transaction log holds the write as one transaction with its pinned values
    And "rewind-bank" and "rewind-bank-copy" hold the same row, with the same id and booked_at

  @id:scn~statement-intake.exclusive-write-submitter-writes-a-transfer-sent-through-sgc-jdbc~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario: Write Anna's transfer sent through sgc-jdbc, with the same row on every database
    Given the teller is logged in to the gateway through sgc-jdbc with a password
    When the teller sends Anna's transfer of 50 through sgc-jdbc
    Then the teller is answered with 1 changed row after "rewind-bank" applied the transfer
    And "rewind-bank" and "rewind-bank-copy" hold the same row, with the same id and booked_at

  @id:scn~statement-intake.exclusive-write-submitter-writes-a-transfer-bound-as-untyped-text-through-sgc-jdbc~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario: Write Anna's transfer bound as untyped text through sgc-jdbc, as Semantic Graph Composer binds it
    Given the teller is logged in to the gateway through sgc-jdbc with a password
    When the teller sends Anna's transfer of 50 through sgc-jdbc with untyped parameters
    Then the teller is answered with 1 changed row after "rewind-bank" applied the transfer
    And "rewind-bank" and "rewind-bank-copy" hold the same row, with the same id and booked_at

  @id:scn~statement-intake.exclusive-write-submitter-answers-an-asynchronous-write-once-logged~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario: Answer an asynchronous write once the log holds it
    When teller writes "/* sgc: async */ INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), 20, now())"
    Then teller is answered with the transaction's ID once the schema's transaction log holds it
    And "rewind-bank" and "rewind-bank-copy" hold the same row soon after

  @id:scn~statement-intake.exclusive-write-submitter-applies-a-resend-once~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario: Apply a resend under the same idempotency key once
    Given teller wrote "/* sgc: async key='transfer-7' */ INSERT INTO bank.transfers (id, amount, booked_at) VALUES ('7a0c5f5e-1d1b-4c55-9f43-1e0c6d1d2b77', 70, now())"
    When teller resends the same transaction with the idempotency key "transfer-7"
    Then teller is answered with the first transaction's ID
    And "rewind-bank" and "rewind-bank-copy" each hold the row once

  @id:scn~statement-intake.exclusive-write-submitter-answers-a-constraint-violation-as-postgresql-does~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario Outline: Answer a constraint violation with PostgreSQL's SQLSTATE, keep no row, and name no value
    Given "bank.transfers" holds a row with id "0b5e1d40-9f6c-4a7e-8d2a-3c1f0e9b7a11"
    When teller sends "INSERT INTO bank.transfers (id, amount, booked_at) VALUES ('0b5e1d40-9f6c-4a7e-8d2a-3c1f0e9b7a11', 5, now())" as <shape>
    Then teller gets SQLSTATE "23505", as PostgreSQL answers the same statement as <shape>, with an error code and a mitigation
    And the answer, the gateway's log, its metrics, and its apply runs do not contain "0b5e1d40-9f6c-4a7e-8d2a-3c1f0e9b7a11"
    And neither database keeps a row of the write, and the schema's transaction log marks it discarded

    Examples:
      | shape                                  |
      | a plain statement                      |
      | a prepared execution                   |
      | the COMMIT of a transaction that held it |

  @id:scn~statement-intake.exclusive-write-submitter-runs-a-structure-change-as-the-owner-role~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario: Run a structure change on every database as the schema's owner role
    When Dana runs "CREATE TABLE bank.notes (id bigint primary key, text text)" through the gateway
    Then Dana is answered "CREATE TABLE" after "rewind-bank" applied it
    And on "rewind-bank" and "rewind-bank-copy" table "bank.notes" exists and belongs to the schema's owner role "bank_owner"

  @id:scn~statement-intake.exclusive-write-submitter-creates-an-unqualified-table-in-the-sessions-schema~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario: Create a table named without its schema in the session's schema on every database
    When Dana runs "CREATE TABLE notes (id bigint primary key, text text)" through the gateway with the search path "bank"
    Then Dana is answered "CREATE TABLE" after "rewind-bank" applied it
    And on "rewind-bank" and "rewind-bank-copy" table "bank.notes" exists and belongs to the schema's owner role "bank_owner"

  @id:scn~statement-intake.exclusive-write-submitter-creates-an-unqualified-table-after-set-config-sets-the-search-path~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario: Create a table named without its schema after set_config set the session's search path, as Flyway does
    When Dana sets the search path "bank" with set_config and runs "CREATE TABLE notes (id bigint primary key, text text)" through the gateway
    Then Dana is answered "CREATE TABLE" after "rewind-bank" applied it
    And on "rewind-bank" and "rewind-bank-copy" table "bank.notes" exists and belongs to the schema's owner role "bank_owner"

  @Slow
  @id:scn~statement-intake.exclusive-write-submitter-refuses-a-write-whose-outcome-is-not-known-yet~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario: Refuse a write retryably when its outcome is not known by its deadline
    Given "rewind-bank" does not answer
    When teller writes "INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), 30, now())"
    Then after the write's deadline and one apply attempt teller is refused with a retryable error code that names the transaction's ID
    And once "rewind-bank" answers again, neither database keeps the write, and SHOW GATEWAY OUTCOME of its transaction ID answers state "dead letter" with SQLSTATE "57014"

  @id:scn~statement-intake.exclusive-write-submitter-refuses-a-write-when-object-storage-is-unreachable~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario: Refuse a write retryably when the object storage does not answer, and keep nothing
    Given the object storage does not answer
    When teller writes "INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), 40, now())"
    Then teller is refused with a retryable error code and a mitigation that names the object storage
    And neither database and no log holds the write

  @id:scn~statement-intake.exclusive-write-submitter-orders-writes-of-two-instances~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario: Order the writes of two instances at the same moment once in the log and on every database
    Given teller and Ben are logged in through two gateway instances
    When both write a transfer into "bank.transfers" at the same moment
    Then the schema's transaction log holds each write once, in one order
    And "rewind-bank" and "rewind-bank-copy" applied them in that order

  @id:scn~statement-intake.exclusive-write-submitter-starts-a-new-log-after-a-drop~1
  # Covers: req~write-an-exclusive-replicable-virtual-schema-through-its-transaction-log~1
  # Covers: uc~statement-intake.exclusive-write-submitter~1
  # Needs: at
  Scenario: Keep the log after a drop, and start a new log with its own identity on a new declaration
    Given teller wrote a transfer into "bank.transfers"
    When Dana drops the exclusive replicable virtual schema "bank" and declares it again
    Then the old log's objects stay for the retention "sgc.gateway.buffer.retention"
    And the new declaration's log has another identity, and no database applies an entry of the old log
