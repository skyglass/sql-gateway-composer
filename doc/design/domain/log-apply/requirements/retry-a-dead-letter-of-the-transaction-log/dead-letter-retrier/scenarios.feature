Feature: dead-letter-retrier
  An administrator retries a repaired dead letter of an exclusive replicable virtual schema once, on every database.

  Background:
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"

  @id:scn~log-apply.dead-letter-retrier-applies-a-repaired-dead-letter-once-on-every-database~1
  # Covers: req~retry-a-dead-letter-of-the-transaction-log~1
  # Covers: uc~log-apply.dead-letter-retrier~1
  # Needs: at
  Scenario: Apply a repaired dead letter once on every database
    Given the transfer 41 is a dead letter of reference "rewind-bank" for a key violation
    And the DBA removed the row that caused the violation on every database
    When teller, a writer of schema "bank", runs "RETRY GATEWAY DEAD LETTER" for the transfer 41
    Then the transfer 41 is in "bank.transfers" once on "rewind-bank" and on "rewind-bank-copy"
    And "SHOW GATEWAY OUTCOME" of the dead letter names the retry's transaction ID

  @id:scn~log-apply.dead-letter-retrier-adds-nothing-on-a-second-retry~1
  # Covers: req~retry-a-dead-letter-of-the-transaction-log~1
  # Covers: uc~log-apply.dead-letter-retrier~1
  # Needs: at
  Scenario: Add nothing on a second retry of the same dead letter
    Given teller retried the repaired dead letter of the transfer 41 and every database applied it
    When teller runs "RETRY GATEWAY DEAD LETTER" for the transfer 41 again
    Then the answer names the first retry's transaction ID
    And the transaction log of schema "bank" holds no new transaction

  @id:scn~log-apply.dead-letter-retrier-keeps-a-failed-retry-as-a-dead-letter-of-its-own~1
  # Covers: req~retry-a-dead-letter-of-the-transaction-log~1
  # Covers: uc~log-apply.dead-letter-retrier~1
  # Needs: at
  Scenario: Keep a retry that fails again as a dead letter of its own
    Given the transfer 42 is a dead letter of reference "rewind-bank" for a key violation
    When teller, a writer of schema "bank", runs "RETRY GATEWAY DEAD LETTER" for the transfer 42
    Then the retry is a dead letter of its own with SQLSTATE "23505"
    And the dead letter of the transfer 42 is unchanged

  @id:scn~log-apply.dead-letter-retrier-refuses-a-login-that-may-not-write-the-schema~1
  # Covers: req~retry-a-dead-letter-of-the-transaction-log~1
  # Covers: uc~log-apply.dead-letter-retrier~1
  # Needs: at
  Scenario: Refuse the retry of a login that may not write the schema
    Given the transfer 43 is a dead letter of reference "rewind-bank" for a key violation
    And auditor, who is no member of "bank_writer", is logged in through the gateway on database "rewind-bank"
    When auditor runs "RETRY GATEWAY DEAD LETTER" for the transfer 43
    Then the retry is refused with SQLSTATE "42501", and the transaction log of schema "bank" holds no new transaction
