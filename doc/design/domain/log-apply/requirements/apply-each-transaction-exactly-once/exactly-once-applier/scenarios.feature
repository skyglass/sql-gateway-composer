Feature: exactly-once-applier
  The leader of the instance group applies an exclusive replicable virtual schema's log to each database in position
  order, many log transactions in one commit. The applied position is stored in the database in the same commit, so
  every log transaction is applied exactly once, also after a failed commit, a crash, or a change of leader.

  Background:
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"

  @id:scn~log-apply.exactly-once-applier-rolls-back-position-with-failed-commit~1
  # Covers: req~apply-each-transaction-exactly-once~1
  # Covers: uc~log-apply.exactly-once-applier~1
  # Needs: at
  Scenario: Keep the applied position when the PostgreSQL commit fails
    Given the next commit of the apply on "rewind-bank-copy" fails transiently once
    And the teller wrote transfer 11 through the gateway
    When the apply runs twice
    Then "rewind-bank-copy" holds transfer 11 once
    And the applied position of "rewind-bank-copy" is the position of transfer 11

  @id:scn~log-apply.exactly-once-applier-takes-over-after-instance-stop~1
  # Covers: req~apply-each-transaction-exactly-once~1
  # Covers: uc~log-apply.exactly-once-applier~1
  # Needs: at
  Scenario: Take over a database after the applying instance stopped
    Given the teller wrote transfers 11 to 15 through the gateway
    And instance "gw-1" stopped right after "rewind-bank-copy" committed transfers 11 to 13
    When instance "gw-2", the new leader, runs the apply
    Then the apply executed transfers 14 and 15 only on "rewind-bank-copy"
    And "rewind-bank-copy" holds each of transfers 11 to 15 once

  @id:scn~log-apply.exactly-once-applier-fences-former-apply-master~1
  # Covers: req~apply-each-transaction-exactly-once~1
  # Covers: uc~log-apply.exactly-once-applier~1
  # Needs: at
  Scenario: Roll back an apply by a former leader
    Given the teller wrote transfer 11 through the gateway
    And instance "gw-2", the new leader, applied transfer 11
    When instance "gw-1", still assuming it leads, applies transfer 11
    Then the apply of instance "gw-1" is rolled back
    And "rewind-bank-copy" holds transfer 11 once

  @id:scn~log-apply.exactly-once-applier-records-a-run-after-a-crash~1
  # Covers: req~apply-each-transaction-exactly-once~1
  # Covers: uc~log-apply.exactly-once-applier~1
  # Needs: at
  Scenario: Account for every applied transfer in the recorded batches, also after a crash
    Given the teller wrote transfers 11 to 15 through the gateway
    And instance "gw-1" stopped right after "rewind-bank-copy" committed transfers 11 to 13
    When instance "gw-2", the new leader, runs the apply
    Then the recorded batches of "rewind-bank-copy" cover each of transfers 11 to 15 once, with no gap

  @pending @id:scn~log-apply.exactly-once-applier-makes-no-dead-letter-of-an-outage~1
  # Covers: req~apply-each-transaction-exactly-once~1
  # Covers: uc~log-apply.exactly-once-applier~1
  Scenario Outline: Keep no dead letter when the apply stops for a reason other than a data error
    Given teller wrote a deposit into "bank.deposit" through the gateway
    When the apply on "rewind-bank" stops because <cause>
    Then the deposit is not a dead letter, and the applied position stays before it
    And once <recovery>, the deposit is applied once

    Examples:
      | cause                              | recovery                    |
      | the database does not answer       | the database answers again  |
      | a new leader applied with a higher term | the new leader applies the log |

  @pending @id:scn~log-apply.exactly-once-applier-keeps-a-repeated-dead-letter-once~1
  # Covers: req~apply-each-transaction-exactly-once~1
  # Covers: uc~log-apply.exactly-once-applier~1
  Scenario: Keep one dead letter when its commit is repeated after a crash
    Given teller wrote a deposit that "rewind-bank" refuses with a key violation
    And the gateway instance stopped after the dead letter was committed and before its outcome was recorded
    When the next leader applies the log
    Then the deposit has one dead letter on "rewind-bank", and the transactions after it are applied once
