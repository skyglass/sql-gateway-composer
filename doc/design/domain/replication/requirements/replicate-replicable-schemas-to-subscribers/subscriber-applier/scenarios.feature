Feature: subscriber-applier
  Every committed transaction of a replicable schema must be applied to each subscriber once, in commit order, with the subscriber's applied position stored in the same transaction.

  @pending @id:scn~replication.subscriber-applier-applies-a-committed-transaction-to-each-subscriber~1
  # Covers: req~replicate-replicable-schemas-to-subscribers~1
  # Covers: uc~replication.subscriber-applier~1
  Scenario: Apply a committed transaction to each subscriber
    Given schema "bank" is replicable with subscriber "replica-1"
    When the client places account "acc-42" through the gateway
    Then "replica-1" holds the same events and state of account "acc-42" and its applied position advanced

  @id:scn~replication.subscriber-applier-applies-the-log-to-every-database-of-an-exclusive-schema~1
  # Covers: req~replicate-replicable-schemas-to-subscribers~1
  # Covers: uc~replication.subscriber-applier~1
  # Needs: at
  Scenario: Apply each transaction of an exclusive schema's log to every database once, in log order
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    When teller writes three transfers through the gateway
    Then "rewind-bank" and "rewind-bank-copy" applied them once each, in log order
    And each database's applied position moved in the same commit as its rows

  @id:scn~replication.subscriber-applier-catches-up-a-database-that-was-down~1
  # Covers: req~replicate-replicable-schemas-to-subscribers~1
  # Covers: uc~replication.subscriber-applier~1
  # Needs: at
  Scenario: Catch up a database that was down, in log order
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And "rewind-bank-copy" does not answer
    When teller writes two transfers through the gateway, and "rewind-bank-copy" answers again
    Then "rewind-bank-copy" applies both transfers once, in log order, and holds the same rows as "rewind-bank"

  @id:scn~replication.subscriber-applier-catches-up-a-database-restored-from-an-old-backup~1
  # Covers: req~replicate-replicable-schemas-to-subscribers~1
  # Covers: uc~replication.subscriber-applier~1
  # Needs: at
  Scenario: Catch up a database restored from a backup older than the write log's retention
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And the DBA backed up "rewind-bank-copy", and teller then wrote three transfers through the gateway
    And every database applied them, and the write log's retention passed
    When the DBA restores "rewind-bank-copy" from its backup
    Then "rewind-bank-copy" applies the three transfers again once, in log order, and holds the same rows as "rewind-bank"

  @id:scn~replication.subscriber-applier-fences-a-former-leaders-apply~1
  # Covers: req~replicate-replicable-schemas-to-subscribers~1
  # Covers: uc~replication.subscriber-applier~1
  # Needs: at
  Scenario: Change nothing by the apply of a former leader
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And a new leader applied the log of schema "bank" on "rewind-bank-copy" with a higher term
    When the former leader's apply commits a transaction on "rewind-bank-copy"
    Then it changes no row and records nothing, and it stops as fenced

  @id:scn~replication.subscriber-applier-halts-at-a-damaged-chunk~1
  # Covers: req~replicate-replicable-schemas-to-subscribers~1
  # Covers: uc~replication.subscriber-applier~1
  # Needs: at
  Scenario Outline: Halt the log at a damaged or missing chunk
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And teller wrote two transfers that the log holds in one chunk
    When the chunk is <damage> in the object storage before "rewind-bank-copy" applied it
    Then the log halts at the chunk's first position, and no database applies an entry at or after it
    And the gateway's readiness names schema "bank" and the chunk's first position
    And once the chunk is restored, the log goes on and "rewind-bank-copy" catches up

    Examples:
      | damage  |
      | changed |
      | removed |

  @id:scn~replication.subscriber-applier-catches-up-past-the-kept-outcomes~1
  # Covers: req~replicate-replicable-schemas-to-subscribers~1
  # Covers: uc~replication.subscriber-applier~1
  # Needs: at
  Scenario: Catch up a database by the reference's exclusions alone, also after a restart from the snapshot
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And "rewind-bank-copy" does not answer
    And teller wrote five transfers through the gateway, and "rewind-bank" refused the second as a dead letter
    When the gateway instances restart from their snapshot, and "rewind-bank-copy" answers again
    Then "rewind-bank-copy" applies the other four transfers once, in log order, and skips the second
    And "rewind-bank-copy" holds the same rows as "rewind-bank"

  @id:scn~replication.subscriber-applier-halts-a-database-at-a-failure-the-reference-did-not-have~1
  # Covers: req~replicate-replicable-schemas-to-subscribers~1
  # Covers: uc~replication.subscriber-applier~1
  # Needs: at
  Scenario: Halt a database at a transaction it fails that the reference applied
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And the DBA inserted the transfer 12 into "bank.transfers" of "rewind-bank-copy" by hand
    When teller writes the transfers 11, 12, and 13 through the gateway
    Then "rewind-bank" applies all three
    And "rewind-bank-copy" applies the transfer 11, keeps no dead letter, and stops before the transfer 12
    And the gateway logs a warning code naming "rewind-bank-copy", schema "bank", the position of the transfer 12, and SQLSTATE "23505", with its mitigation

  @id:scn~replication.subscriber-applier-resumes-a-halted-database~1
  # Covers: req~replicate-replicable-schemas-to-subscribers~1
  # Covers: uc~replication.subscriber-applier~1
  # Needs: at
  Scenario: Apply on from the halt once the copy is repaired
    Given "rewind-bank-copy" halted its apply of schema "bank" before the transfer 12
    When the DBA removes the hand-made transfer 12 from "rewind-bank-copy"
    Then "rewind-bank-copy" applies the transfers 12 and 13 once, in log order, and holds the same rows as "rewind-bank"

  @id:scn~replication.subscriber-applier-answers-the-reference-before-a-lagging-subscriber~1
  # Covers: req~replicate-replicable-schemas-to-subscribers~1
  # Covers: uc~replication.subscriber-applier~1
  # Needs: at
  Scenario: Answer a synchronous write from the reference while a subscriber waits on a lock
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And a session of the DBA holds a lock on "bank.transfers" of "rewind-bank-copy"
    When teller writes a transfer synchronously through the gateway
    Then the write is answered within its deadline from the outcome of "rewind-bank"
    And "rewind-bank-copy" applies the transfer once the lock is released

