Feature: buffered-batch-applier
  The leader applies a buffered schema's asynchronous transactions in the order of its write log, many in one
  PostgreSQL transaction, each once; a transaction that fails is kept as a dead letter and blocks nothing. A schema
  the apply login can no longer use loses its registration once its log is applied.

  Background:
    Given the DBA created role "teller" with a password and its grants on schemas "accounts" and "transfers"
    And the gateway's apply login may write the schema "transfers" of reference "rewind-bank"

  @Slow
  @id:scn~log-apply.buffered-batch-applier-applies-many-transactions-in-one-commit~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  Scenario: Apply 200 asynchronous deposits with fewer PostgreSQL commits than transactions, in log order
    When the teller sends 200 asynchronous deposits through the gateway
    Then every deposit is in "transfers.transfer" once the gateway applied the log
    And "rewind-bank" committed fewer than 200 transactions for them
    And the deposits were applied in the order of the log

  @id:scn~log-apply.buffered-batch-applier-dead-letters-a-failing-transaction~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  Scenario: Keep a deposit PostgreSQL refuses at apply as a dead letter, and apply the rest of its batch
    Given the DBA inserted the row 20 into "transfers.transfer" directly
    When the teller sends asynchronous deposits 19, 20, and 21 through the gateway
    Then the deposits 19 and 21 are in "transfers.transfer" once the gateway applied the log
    And the deposit 20 is a dead letter with SQLSTATE "23505"
    And the teller's next statement in the session gets a notice of warning code "W-SGC-97" naming it

  @id:scn~log-apply.buffered-batch-applier-records-a-write-that-changed-no-row~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  # Needs: at
  Scenario: Record an asynchronous update that lost the race to another as a write that changed no row
    Given the DBA inserted the row 4731 into "transfers.transfer" directly
    When the teller sends the asynchronous updates "pay-4731-a" and "pay-4731-b" of row 4731 from amount 1 to 2
    Then the instance group's outcome of the key "pay-4731-a" shows 1 changed row once the gateway applied the log
    And the instance group's outcome of the key "pay-4731-b" shows 0 changed rows
    And the metric "sgc.gateway.apply.unchanged-writes" of schema "transfers" grew by 1

  @id:scn~log-apply.buffered-batch-applier-applies-with-its-own-login~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  Scenario: Apply with the gateway's apply login, which acts for no one
    When the teller sends an asynchronous deposit through the gateway
    Then "rewind-bank" saw it written by the apply login, without SET ROLE

  @id:scn~log-apply.buffered-batch-applier-ends-the-registration-of-a-dropped-schema~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  # Needs: at
  Scenario: End the registration of a schema the DBA dropped once its log is applied
    Given the teller's asynchronous deposit 30 was applied to "transfers.transfer"
    When the DBA drops the schema "transfers"
    Then the gateway ends the registration of schema "transfers" with the audit row "BUFFERED -> -" by "gateway apply"
    And the teller's next asynchronous deposit 35 is refused with SQLSTATE "42501", as on a schema that was never registered

  @id:scn~log-apply.buffered-batch-applier-dead-letters-what-is-unapplied-before-a-registration-ends~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  # Needs: at
  Scenario: Keep the unapplied deposits of a dropped schema as dead letters before its registration ends
    Given the apply of every buffered schema is held
    And the teller sent the asynchronous deposits 31 and 32 through the gateway
    When the DBA drops the schema "transfers" and the apply resumes
    Then the deposits 31 and 32 are dead letters with SQLSTATE "42P01"
    And the gateway ends the registration of schema "transfers" with the audit row "BUFFERED -> -" by "gateway apply"

  @id:scn~log-apply.buffered-batch-applier-keeps-the-registration-when-one-table-is-refused~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  # Needs: at
  Scenario: Keep the registration when the apply login may not write one table, and keep only that write as a dead letter
    Given the teller's asynchronous deposit 38 was applied to "transfers.transfer"
    And the DBA added the table "transfers.fee" and granted its writes to the teller only
    When the teller sends the asynchronous fee 33 through the gateway
    Then the fee 33 is a dead letter with SQLSTATE "42501"
    And schema "transfers" stays registered, without an audit row by "gateway apply"

  @id:scn~log-apply.buffered-batch-applier-registers-a-dropped-schema-again-at-its-next-write~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  # Needs: at
  Scenario: Register a schema again at its next asynchronous write after its registration ended, and continue its log
    Given the gateway ended the registration of schema "transfers" after the DBA dropped it
    And the DBA created the schema "transfers" again with its grants to the teller and the apply login
    When the teller sends the asynchronous deposit 34 through the gateway
    Then the row 34 of "transfers.transfer" exists once the gateway applied the log
    And schema "transfers" is registered again with the audit row "- -> BUFFERED"


  @id:scn~log-apply.buffered-batch-applier-refuses-a-transaction-over-the-changed-row-limit~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  # Needs: at
  Scenario: Keep a transaction that changes more rows than the limit as a dead letter, and apply the rest of its batch
    Given the changed-row limit of the apply is 1000
    And the DBA inserted the rows 50000 to 51000 into "transfers.transfer" directly
    When the teller sends an asynchronous deposit 44, an update of the rows 50000 to 51000, and a deposit 45 through the gateway
    Then the deposits 44 and 45 are in "transfers.transfer" once the gateway applied the log
    And the update is a dead letter with SQLSTATE "54000" whose reason names the changed-row limit, and the rows 50000 to 51000 are unchanged

  @id:scn~log-apply.buffered-batch-applier-warns-of-an-old-unapplied-entry~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  # Needs: at
  Scenario: Warn once when the oldest unapplied entry of a schema is older than its limit
    Given the age limit of an unapplied entry is 1 second
    And the apply of every buffered schema is held
    When the teller sends the asynchronous deposit 46 through the gateway
    Then the age of the oldest unapplied entry of schema "transfers" passes 1 second
    And the gateway logs one warning "W-SGC-178" with a mitigation that names schema "transfers"
    And once the apply goes on and the deposit 46 is applied, the age of schema "transfers" is 0

  @pending
  @id:scn~log-apply.buffered-batch-applier-keeps-its-session-for-the-leaders-term~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  Scenario: Keep one apply session and the applied position for the leader's term, and read them again after a change
    When the teller sends asynchronous deposits through the gateway in three apply runs
    Then the apply opened one session to "rewind-bank" for the three runs and read the applied position once
    And after another instance becomes the leader, its apply opens its own session and reads the position again

  @pending
  @id:scn~log-apply.buffered-batch-applier-loses-nothing-in-a-crash~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  Scenario: Apply a deposit answered before a crash once after the restart
    Given the applier stops before it applies
    When the teller sends an asynchronous deposit through the gateway and the gateway restarts
    Then the deposit is in "transfers.transfer" once, after the gateway applied the log

  @pending
  @id:scn~log-apply.buffered-batch-applier-takes-two-instances-writes-once~1
  # Covers: req~apply-buffered-writes-in-batches~2
  # Covers: uc~log-apply.buffered-batch-applier~1
  Scenario: Two instances write the same schema's log at once, and every transaction is applied once
    When two instances take 100 asynchronous deposits each at the same time
    Then all 200 deposits are in "transfers.transfer" once the gateway applied the log, each once
