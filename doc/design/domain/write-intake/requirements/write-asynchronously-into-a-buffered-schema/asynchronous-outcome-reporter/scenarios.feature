@integration
Feature: Show the outcome of an asynchronous transaction
  A client asks the gateway for the outcome of its asynchronous transaction by its idempotency key or its transaction
  ID, without any grant on the gateway's apply schema. The gateway answers from its instance group, on any instance:
  buffered, applied with the row count of each statement, or dead letter with its SQLSTATE and error code, never the
  database's message. A key answers only the transactions its own role wrote; a transaction ID answers any role that
  may use the schema. A key or ID the gateway no longer remembers answers no row.

  Background:
    Given the DBA created role "teller" with a password and its grants on schemas "accounts" and "transfers"
    And the gateway's apply login may write the schema "transfers" of reference "rewind-bank"
    And the DBA gave the gateway the catalog login of reference "rewind-bank"

  @id:scn~write-intake.asynchronous-outcome-reporter-shows-a-buffered-transaction~1
  # Covers: req~write-asynchronously-into-a-buffered-schema~1
  # Covers: uc~write-intake.asynchronous-outcome-reporter~1
  # Needs: at
  Scenario: Show a transaction that waits for the apply as buffered
    Given the gateway's apply of buffered schemas is held
    And the teller wrote "/* sgc: async key='pay-4751' */ INSERT INTO transfers.transfer (id, amount) VALUES (4751, 10)" through the gateway
    When the teller asks for the outcome with "SHOW GATEWAY OUTCOME 'pay-4751'"
    Then the gateway answers one row with the schema "transfers", the state "buffered", and the transaction ID of the write
    And the row has no row counts, no SQLSTATE, and no error code

  @id:scn~write-intake.asynchronous-outcome-reporter-shows-an-applied-transaction-with-its-row-counts~1
  # Covers: req~write-asynchronously-into-a-buffered-schema~1
  # Covers: uc~write-intake.asynchronous-outcome-reporter~1
  # Needs: at
  Scenario: Show an applied transaction with the row count of each statement
    Given the teller wrote in one transaction "/* sgc: async key='pay-4752' */ INSERT INTO transfers.transfer (id, amount) VALUES (4752, 10)" and "UPDATE transfers.transfer SET amount = 11 WHERE id = 4752 AND amount = 99"
    And the row 4752 of "transfers.transfer" exists once the gateway applied the log
    When the teller asks for the outcome with "SHOW GATEWAY OUTCOME 'pay-4752' WAIT '5 s'"
    Then the gateway answers one row with the schema "transfers", the state "applied", and the transaction ID of the write
    And the row counts are "1,0"

  @id:scn~write-intake.asynchronous-outcome-reporter-shows-a-dead-letter-with-its-sqlstate-and-error-code~1
  # Covers: req~write-asynchronously-into-a-buffered-schema~1
  # Covers: uc~write-intake.asynchronous-outcome-reporter~1
  # Needs: at
  Scenario: Show a dead letter with its SQLSTATE and error code, without the database's message
    Given the DBA inserted the row 4753 into "transfers.transfer" directly
    And the teller wrote "/* sgc: async key='pay-4753' */ INSERT INTO transfers.transfer (id, amount) VALUES (4753, 10)" through the gateway
    And the key "pay-4753" has one dead letter
    When the teller asks for the outcome with "SHOW GATEWAY OUTCOME 'pay-4753' WAIT '5 s'"
    Then the gateway answers one row with the schema "transfers", the state "dead letter", and the transaction ID of the write
    And the row has the SQLSTATE "23505" and the error code "W-SGC-97"
    And no column of the row holds the database's message

  @id:scn~write-intake.asynchronous-outcome-reporter-shows-a-transaction-the-version-guard-refused~1
  # Covers: req~write-asynchronously-into-a-buffered-schema~1
  # Covers: uc~write-intake.asynchronous-outcome-reporter~1
  # Needs: at
  Scenario: Show a transaction that the user guide's version guard refused as a dead letter
    Given the table "transfers.account" has the version guard of the user guide
    And the DBA inserted the account 4754 with the version 1
    And the teller wrote in one transaction "/* sgc: async key='pay-4754-a' */ UPDATE transfers.account SET balance = 20, version = 2 WHERE id = 4754"
    And the teller wrote in one transaction "/* sgc: async key='pay-4754-b' */ UPDATE transfers.account SET balance = 30, version = 2 WHERE id = 4754"
    And the key "pay-4754-b" has one dead letter
    When the teller asks for the outcome with "SHOW GATEWAY OUTCOME 'pay-4754-b' WAIT '5 s'"
    Then the gateway answers one row with the schema "transfers", the state "dead letter", and the transaction ID of the write
    And the row has the SQLSTATE "P0001" and the error code "W-SGC-97"

  @id:scn~write-intake.asynchronous-outcome-reporter-finds-a-transaction-by-its-transaction-id~1
  # Covers: req~write-asynchronously-into-a-buffered-schema~1
  # Covers: uc~write-intake.asynchronous-outcome-reporter~1
  # Needs: at
  Scenario: Find a transaction without a key by the transaction ID the gateway answered
    Given the teller wrote "/* sgc: async */ INSERT INTO transfers.transfer (id, amount) VALUES (4755, 10)" through the gateway
    And the row 4755 of "transfers.transfer" exists once the gateway applied the log
    When the teller asks for the outcome of the transaction ID of the write with WAIT '5 s'
    Then the gateway answers one row with the schema "transfers", the state "applied", and the transaction ID of the write

  @id:scn~write-intake.asynchronous-outcome-reporter-answers-another-role-only-by-the-transaction-id~1
  # Covers: req~write-asynchronously-into-a-buffered-schema~1
  # Covers: uc~write-intake.asynchronous-outcome-reporter~1
  # Needs: at
  Scenario: Answer another role no row for a key, and the row for the transaction ID
    Given the teller wrote "/* sgc: async key='pay-4756' */ INSERT INTO transfers.transfer (id, amount) VALUES (4756, 10)" through the gateway
    And the auditor's role may read "transfers.transfer"
    When the auditor asks for the outcome with "SHOW GATEWAY OUTCOME 'pay-4756'"
    Then the gateway answers no row
    And the auditor gets one row for the transaction ID of the write

  @id:scn~write-intake.asynchronous-outcome-reporter-answers-no-row-for-a-schema-the-role-may-not-use~1
  # Covers: req~write-asynchronously-into-a-buffered-schema~1
  # Covers: uc~write-intake.asynchronous-outcome-reporter~1
  # Needs: at
  Scenario: Answer no row for a transaction of a schema the role may not use
    Given the teller wrote "/* sgc: async key='pay-4757' */ INSERT INTO transfers.transfer (id, amount) VALUES (4757, 10)" through the gateway
    And the auditor's role may not use the schema "transfers"
    When the auditor asks for the outcome of the transaction ID of the write
    Then the gateway answers no row

  @id:scn~write-intake.asynchronous-outcome-reporter-answers-no-row-for-an-unknown-key~1
  # Covers: req~write-asynchronously-into-a-buffered-schema~1
  # Covers: uc~write-intake.asynchronous-outcome-reporter~1
  # Needs: at
  Scenario: Answer no row for a key the gateway does not remember
    When the teller asks for the outcome with "SHOW GATEWAY OUTCOME 'pay-never-sent'"
    Then the gateway answers no row

  @id:scn~write-intake.asynchronous-outcome-reporter-waits-for-the-apply~1
  # Covers: req~write-asynchronously-into-a-buffered-schema~1
  # Covers: uc~write-intake.asynchronous-outcome-reporter~1
  # Needs: at
  Scenario: Wait for the apply of a buffered transaction
    Given the gateway's apply of buffered schemas is held
    And the teller wrote "/* sgc: async key='pay-4758' */ INSERT INTO transfers.transfer (id, amount) VALUES (4758, 10)" through the gateway
    When the teller asks for the outcome with "SHOW GATEWAY OUTCOME 'pay-4758' WAIT '1 s'"
    Then the gateway answers after about 1 second one row with the state "buffered"
    And once the gateway's apply is released, "SHOW GATEWAY OUTCOME 'pay-4758' WAIT '5 s'" answers the state "applied" before 5 seconds

  @pending @id:scn~write-intake.asynchronous-outcome-reporter-shows-the-stages-of-a-transaction~1
  # Covers: req~write-asynchronously-into-a-buffered-schema~1
  # Covers: uc~write-intake.asynchronous-outcome-reporter~1
  Scenario: Show when a transaction was accepted, durable, and applied on each database, and where it waits
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.deposit"
    And "rewind-bank-copy" does not answer
    And teller wrote "/* sgc: async key='dep-95' */ INSERT INTO bank.deposit (id, amount) VALUES (95, 10)" through the gateway
    When the gateway applied the log on "rewind-bank"
    Then "SHOW GATEWAY OUTCOME 'dep-95'" shows when the instance group accepted it, when it was durable in the log, and when "rewind-bank" applied it
    And it shows that the transaction waits on "rewind-bank-copy"
