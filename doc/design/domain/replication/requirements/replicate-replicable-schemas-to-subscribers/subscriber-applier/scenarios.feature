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
