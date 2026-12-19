@pending
Feature: fetch-the-year-end-report-later
  Ben must be able to submit the year-end balance report as a long read, close his SQL tool, and fetch the result an hour later through another gateway instance, while "statement-worker" cannot fetch it.

  @component
  @id:scn~rewind-bank.fetches-the-year-end-report-through-another-instance~1
  # Covers: req~rewind-bank.fetch-the-year-end-report-later~1
  Scenario: Fetches the Year-End Report Through Another Instance
    Given Ben submitted the year-end balance report with the key "year-end-2026" through instance "gw-1" and closed his SQL tool
    When Ben asks for the report's status through instance "gw-2" after it completed
    Then the state is "completed" with one row per account
    And Ben fetches all rows through instance "gw-2"
    And "statement-worker" is refused the report's status and result with SQLSTATE "42501"
