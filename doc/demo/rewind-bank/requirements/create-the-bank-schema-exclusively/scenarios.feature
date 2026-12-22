@pending
Feature: create-the-bank-schema-exclusively
  Dana declares the empty schema bank on the reference and one subscriber as an exclusive replicable virtual schema, sees both databases ready, and learns that accounts waits for the transaction log.

  @component
  @id:scn~rewind-bank.declares-the-bank-schema-on-the-reference-and-a-subscriber~1
  # Covers: req~rewind-bank.create-the-bank-schema-exclusively~1
  Scenario: Declares the Bank Schema on the Reference and a Subscriber
    Given the DBA created the empty schema "bank" on the reference and the subscriber, owned by the apply login's role
    When Dana declares "bank" as an exclusive replicable virtual schema on the reference and the subscriber
    Then the gateway shows "bank" ready on both databases
    And creating table "accounts" in "bank" is refused until the schema's transaction log is written
