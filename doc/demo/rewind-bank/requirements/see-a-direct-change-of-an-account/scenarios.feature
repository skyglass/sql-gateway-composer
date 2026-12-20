@pending
Feature: see-a-direct-change-of-an-account
  Dana must see that the gateway notices an UPDATE she makes on accounts directly on PostgreSQL, with its commit time, while the gateway's own write is told apart.

  @component
  @id:scn~rewind-bank.sees-a-direct-update-of-an-account-with-its-commit-time~1
  # Covers: req~rewind-bank.see-a-direct-change-of-an-account~1
  Scenario: Sees a Direct Update of an Account with Its Commit Time
    Given the gateway wrote a deposit to account "A-1" of the replicable schema "bank"
    When Dana updates the balance of account "A-1" directly on PostgreSQL
    Then the gateway reports one direct write to "bank.accounts" with its commit time
    And the gateway's own deposit is not reported as a direct write
