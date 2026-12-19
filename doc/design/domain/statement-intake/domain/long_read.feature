@domain
Feature: Long Read
  A read a client submitted to run later, with its own login: admitted within its login's limit, followed through its states, and seen only by its login.

  Background:
    Given at most 2 reads run per login
    And a result lives 1 hour after its read completed
    And a read may run 30 minutes

  @id:scn~domain-long-read_admits-a-submission-below-the-limit~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Submission Below the Limit Is Admitted
    Given "analyst" runs 1 read
    When "analyst" submits a read with the key "k-1"
    Then the read is "submitted" with a new query ID

  @id:scn~domain-long-read_refuses-a-submission-at-the-limit~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Submission at the Limit Is Refused
    Given "analyst" runs 2 reads
    When "analyst" submits a read with the key "k-3"
    Then it is refused with SQLSTATE "53400" and a mitigation that names "max-running-per-client"

  @id:scn~domain-long-read_refuses-a-submission-after-a-role-change~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Submission After a Role Change Is Refused
    Given the session of "analyst" changed its role
    When "analyst" submits a read with the key "k-1"
    Then it is refused with SQLSTATE "0A000" and a mitigation to submit it without the role change

  @id:scn~domain-long-read_answers-a-resend-with-the-same-read~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Resend Under the Same Key Is the Same Read
    Given "analyst" submitted "SELECT 1" with the key "k-1"
    When "analyst" submits "SELECT 1" with the key "k-1" again
    Then the answer is the first query ID, and no second read is admitted

  @id:scn~domain-long-read_refuses-another-statement-under-a-taken-key~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: Another Statement Under a Taken Key Is Refused
    Given "analyst" submitted "SELECT 1" with the key "k-1"
    When "analyst" submits "SELECT 2" with the key "k-1"
    Then it is refused with SQLSTATE "22023" and nothing of the first read

  @id:scn~domain-long-read_completes-a-running-read~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Running Read Completes with Its Row Count
    Given a read of "analyst" is "running"
    When it ends with 1000 rows
    Then the read is "completed" with its start, its end, and 1000 rows

  @id:scn~domain-long-read_cancels-a-running-read~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Running Read Is Cancelled
    Given a read of "analyst" is "running"
    When "analyst" cancels it
    Then the read is "cancelled"

  @id:scn~domain-long-read_keeps-an-end-state~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Read in an End State Never Changes
    Given a read of "analyst" is "completed"
    When "analyst" cancels it
    Then the read stays "completed"

  @id:scn~domain-long-read_expires-after-its-time-to-live~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Completed Read Expires After Its Time to Live
    Given a read of "analyst" completed 1 hour ago
    When its expiry is checked
    Then the read is "expired"

  @id:scn~domain-long-read_fails-a-read-whose-lease-ended~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Running Read Whose Instance Lease Ended Fails
    Given a read of "analyst" is "running" on instance "gw-1"
    When the lease of "gw-1" ends
    Then the read is "failed" with a mitigation to submit it again

  @id:scn~domain-long-read_fails-a-read-over-the-result-size~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Read Whose Result Outgrows Its Limit Fails
    Given a read of "analyst" is "running"
    When its result grows past the result size limit
    Then the read is "failed" with SQLSTATE "54000" and a mitigation that names "max-result-size"

  @id:scn~domain-long-read_shows-a-read-only-to-its-login~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Read Is Shown Only to Its Login
    Given a read of "analyst" is "completed"
    When "teller" asks for it
    Then it is refused with SQLSTATE "42501" and nothing of the read

  @id:scn~domain-long-read_refuses-a-relayed-password-login~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Relayed Password Login Is Refused
    Given "analyst" logged in with a password the gateway only relayed
    When "analyst" submits a read with the key "k-1"
    Then it is refused with SQLSTATE "0A000" and a mitigation that names "token"

  @id:scn~domain-long-read_refuses-a-token-that-expires-before-the-timeout~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Token That Expires Before the Statement Timeout Is Refused
    Given "analyst" logged in with a token that expires in 10 minutes
    When "analyst" submits a read with the key "k-1"
    Then it is refused with SQLSTATE "0A000" and a mitigation that names "statement-timeout"

  @id:scn~domain-long-read_admits-a-token-that-outlives-the-timeout~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Token That Outlives the Statement Timeout Is Admitted
    Given "analyst" logged in with a token that expires in 60 minutes
    When "analyst" submits a read with the key "k-1"
    Then the read is "submitted" with a new query ID

  @id:scn~domain-long-read_fails-a-read-the-database-refused~1
  # Covers: dom~long-read~1
  # Needs: at
  Scenario: A Read the Database Refused Fails With the Database's Error
    Given a read of "analyst" is "running"
    When the database refuses the read with SQLSTATE "42501"
    Then the read is "failed" with SQLSTATE "42501"
