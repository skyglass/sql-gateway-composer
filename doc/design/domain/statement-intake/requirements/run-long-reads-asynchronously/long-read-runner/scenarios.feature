Feature: long-read-runner
  A client must be able to submit a long read, get its query ID at once, and fetch its result later from any gateway instance, with its own login, without holding a connection while the database works.

  Background:
    Given the DBA created role "analyst" with a password and granted it SELECT on "transfers.transfer"
    And the table "transfers.transfer" holds 1000 rows

  @id:scn~statement-intake.long-read-runner-answers-a-submission-with-a-query-id-at-once~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario: Answer a submission with a query ID at once
    When the analyst submits "SELECT id, amount FROM transfers.transfer ORDER BY id" with the key "report-1"
    Then the answer is a query ID, given before the read ends
    And the query's state is "submitted" or "running"

  @id:scn~statement-intake.long-read-runner-reports-a-completed-read-with-its-row-count~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario: Report a completed read with its start, end, and row count
    Given the analyst submitted "SELECT id, amount FROM transfers.transfer ORDER BY id" and closed the connection
    When the analyst asks for the query's status on a new connection after the read ended
    Then the state is "completed" with its start, its end, and 1000 rows

  @id:scn~statement-intake.long-read-runner-fetches-a-result-in-pages~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario: Fetch a result in pages
    Given the analyst's read of 1000 rows completed
    When the analyst fetches the result with LIMIT 400 OFFSET 800
    Then the answer holds the rows 801 to 1000 in the read's order
    And the same page can be fetched again until the result expires

  @id:scn~statement-intake.long-read-runner-fetches-through-another-instance~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario: Fetch the result through another gateway instance
    Given the analyst submitted a read through instance "gw-1" and it completed
    When the analyst fetches the result through instance "gw-2"
    Then the answer holds all 1000 rows

  @id:scn~statement-intake.long-read-runner-refuses-another-login-the-result~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario: Refuse another login the state and the result
    Given the analyst's read completed
    When the teller asks for the query's status and fetches its result
    Then both are refused with SQLSTATE "42501" and a message that names nothing of the read

  @id:scn~statement-intake.long-read-runner-runs-the-read-with-the-clients-own-login~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario: Run the read with the client's own login
    Given the analyst may not read "transfers.account"
    When the analyst submits "SELECT * FROM transfers.account"
    Then the query fails with the database's own refusal, SQLSTATE "42501"

  @id:scn~statement-intake.long-read-runner-gives-a-resent-submission-the-same-query-id~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario: Give a resent submission with the same key the same query ID
    Given the analyst submitted a read with the key "report-2"
    When the analyst submits the same read with the key "report-2" again
    Then the answer is the first submission's query ID, and the read runs once

  @id:scn~statement-intake.long-read-runner-cancels-a-running-read~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario: Cancel a running read
    Given the analyst submitted "SELECT now() AS slept FROM pg_sleep(60)"
    When the analyst cancels the query
    Then its state is "cancelled", and the database no longer runs it

  @id:scn~statement-intake.long-read-runner-expires-a-result-after-its-time-to-live~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario: Expire a result after its time to live
    Given "sgc.gateway.async-queries.result-ttl" is "2s" and the analyst's read completed
    When 2 seconds have passed
    Then the query's state is "expired", and its result table is gone

  @id:scn~statement-intake.long-read-runner-reports-a-read-of-a-stopped-instance-as-failed~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario: Report a read whose instance stopped as failed
    Given the analyst submitted "SELECT now() AS slept FROM pg_sleep(60)" through instance "gw-1"
    When instance "gw-1" stops and its lease ends
    Then instance "gw-2" reports the query "failed" with a mitigation to submit it again

  @id:scn~statement-intake.long-read-runner-refuses-a-submission-over-a-limit~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario Outline: Refuse a submission over a limit, naming its setting
    Given "<setting>" is "<value>"
    When the analyst <does>
    Then it is refused with SQLSTATE "<sqlstate>" and a mitigation that names "<setting>"

    Examples:
      | setting                                       | value | does                                                       | sqlstate |
      | sgc.gateway.async-queries.max-running-per-client | 1     | submits a second read while the first runs                  | 53400    |
      | sgc.gateway.async-queries.max-result-size     | 1KB   | submits a read whose result is larger                      | 54000    |
      | sgc.gateway.async-queries.statement-timeout   | 1s    | submits "SELECT now() AS slept FROM pg_sleep(5)"                      | 57014    |

  @id:scn~statement-intake.long-read-runner-refuses-a-long-read-after-a-role-change~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario: Refuse a long read after a role change, and let the database decide synchronous statements
    Given the analyst's session ran "SET ROLE reporting"
    When the analyst submits a read, and runs "SELECT count(*) FROM transfers.transfer" synchronously
    Then the submission is refused with SQLSTATE "0A000" and a mitigation to submit it without the role change
    And the synchronous read is answered by the database as role "reporting" would be

  @id:scn~statement-intake.long-read-runner-refuses-a-login-it-cannot-keep~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario Outline: Refuse a submission from a login the gateway cannot keep, saying how to log in instead
    Given the analyst logged in <how>
    When the analyst submits a read
    Then it is refused with SQLSTATE "0A000" and a mitigation that names "<instead>"

    Examples:
      | how                                                             | instead  |
      | with a password through PostgreSQL's protocol                   | token    |
      | with a token that expires before the statement timeout ends it | token    |

  @id:scn~statement-intake.long-read-runner-serves-both-protocols~1
  # Covers: req~run-long-reads-asynchronously~1
  # Covers: uc~statement-intake.long-read-runner~1
  # Needs: at
  Scenario Outline: Submit, follow, and fetch a long read through both protocols
    When the analyst logs in <how>, submits a read of 1000 rows, and follows and fetches it
    Then the status and all 1000 rows come back as through PostgreSQL's own driver

    Examples:
      | how                                              |
      | with a password through sgc-jdbc                 |

    @pending
    Examples: with a token, which needs the database's OpenID validator
      | how                                              |
      | with a token through PostgreSQL's protocol       |
      | with a token through sgc-jdbc                    |
