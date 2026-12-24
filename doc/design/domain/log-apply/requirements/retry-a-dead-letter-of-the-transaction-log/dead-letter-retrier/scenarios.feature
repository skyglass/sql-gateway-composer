@pending
Feature: dead-letter-retrier
  An administrator retries a repaired dead letter of an exclusive replicable virtual schema once, on every database.

  @id:scn~log-apply.dead-letter-retrier-applies-a-repaired-dead-letter-once-on-every-database~1
  # Covers: req~retry-a-dead-letter-of-the-transaction-log~1
  # Covers: uc~log-apply.dead-letter-retrier~1
  Scenario: Apply a repaired dead letter once on every database
    Given the deposit "dep-90" into "bank.deposit" is a dead letter of reference "rewind-bank" for a key violation
    And the DBA removed the row that caused the violation on every database
    When administrator "ada" runs "RETRY GATEWAY DEAD LETTER" for "dep-90"
    Then the deposit of "dep-90" is in "bank.deposit" once on "rewind-bank" and on "rewind-bank-copy"
    And "SHOW GATEWAY OUTCOME 'dep-90'" names the retry's transaction ID

  @id:scn~log-apply.dead-letter-retrier-adds-nothing-on-a-second-retry~1
  # Covers: req~retry-a-dead-letter-of-the-transaction-log~1
  # Covers: uc~log-apply.dead-letter-retrier~1
  Scenario: Add nothing on a second retry of the same dead letter
    Given administrator "ada" retried the dead letter "dep-90" and every database applied it
    When administrator "ada" runs "RETRY GATEWAY DEAD LETTER" for "dep-90" again
    Then the answer names the first retry's transaction ID
    And the transaction log of schema "bank" holds no new transaction

  @id:scn~log-apply.dead-letter-retrier-keeps-a-failed-retry-as-a-dead-letter-of-its-own~1
  # Covers: req~retry-a-dead-letter-of-the-transaction-log~1
  # Covers: uc~log-apply.dead-letter-retrier~1
  Scenario: Keep a retry that fails again as a dead letter of its own
    Given the deposit "dep-91" is a dead letter of reference "rewind-bank" for a key violation that is not repaired
    When administrator "ada" runs "RETRY GATEWAY DEAD LETTER" for "dep-91"
    Then the retry is a dead letter of its own with SQLSTATE "23505"
    And the dead letter "dep-91" is unchanged
