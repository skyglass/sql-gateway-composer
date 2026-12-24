Feature: dead-letter-purger
  The gateway deletes the dead letters older than their retention and counts the ones past the alert age.

  Background:
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"

  @id:scn~log-apply.dead-letter-purger-deletes-a-dead-letter-older-than-the-retention~1
  # Covers: req~delete-dead-letters-after-their-retention~1
  # Covers: uc~log-apply.dead-letter-purger~1
  # Needs: at
  Scenario: Delete a dead letter older than the retention with its exclusion
    Given the dead-letter retention is 2 seconds
    And the transfer 44 became a dead letter of reference "rewind-bank"
    When 3 seconds passed and the gateway purged its dead letters
    Then the table "dead_letter" of the apply schema holds no row of the transfer 44 on any database
    And the transaction log of schema "bank" keeps no exclusion of the transfer 44

  @id:scn~log-apply.dead-letter-purger-counts-the-dead-letters-past-the-alert-age~1
  # Covers: req~delete-dead-letters-after-their-retention~1
  # Covers: uc~log-apply.dead-letter-purger~1
  # Needs: at
  Scenario: Count the dead letters past the alert age
    Given the dead-letter alert age is 1 second and the retention 1 minute
    And the transfer 45 became a dead letter of reference "rewind-bank"
    When 2 seconds passed and the gateway purged its dead letters
    Then the gauge "sgc.apply.dead-letters.overdue" of reference "rewind-bank" is 1
    And the table "dead_letter" of the apply schema still holds the dead letter of the transfer 45

  @id:scn~log-apply.dead-letter-purger-refuses-an-alert-age-not-shorter-than-the-retention~1
  # Covers: req~delete-dead-letters-after-their-retention~1
  # Covers: uc~log-apply.dead-letter-purger~1
  # Needs: at
  Scenario: Refuse an alert age not shorter than the retention
    When the gateway starts with the dead-letter alert age 7 days and the retention 7 days
    Then the start is refused with an error code that names both settings and its mitigation
