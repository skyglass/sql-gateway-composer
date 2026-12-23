@domain
Feature: Buffered Apply Batch
  Takes the unapplied log transactions that one database commit applies, within the batch limits.

  @id:scn~domain-buffered-apply-batch_takes-the-longest-run-within-the-limits~1
  # Covers: dom~buffered-apply-batch~1
  # Needs: at
  Scenario Outline: A Batch Takes the Longest Run of Unapplied Transactions Within Every Limit
    Given the batch limits of <transactions> transactions, <statements> statements, and <bytes> bytes
    When a batch is taken from 5 unapplied transactions of 2 statements and 20 bytes each
    Then the batch holds the first <taken> transactions

    Examples:
      | transactions | statements | bytes | taken |
      | 100          | 1000       | 8000  | 5     |
      | 3            | 1000       | 8000  | 3     |
      | 100          | 7          | 8000  | 3     |
      | 100          | 1000       | 50    | 2     |

  @id:scn~domain-buffered-apply-batch_takes-a-larger-transaction-alone~1
  # Covers: dom~buffered-apply-batch~1
  # Needs: at
  Scenario: A Transaction Larger Than a Limit Is Applied Alone
    Given the batch limits of 100 transactions, 1 statements, and 10 bytes
    When a batch is taken from 5 unapplied transactions of 2 statements and 20 bytes each
    Then the batch holds the first 1 transactions

  @id:scn~domain-buffered-apply-batch_refuses-a-limit-below-one~1
  # Covers: dom~buffered-apply-batch~1
  # Needs: at
  Scenario: A Batch Limit Below One Is Refused
    When the batch limits of 0 transactions, 1000 statements, and 8000 bytes are set
    Then the batch limits are refused with error code "E-SGC-113"

  @id:scn~domain-buffered-apply-batch_refuses-a-changed-row-limit-below-one~1
  # Covers: dom~buffered-apply-batch~1
  # Needs: at
  Scenario: A Changed-Row Limit Below One Is Refused
    When the limits of 100 transactions, 1000 statements, 8000 bytes, and 0 changed rows are set
    Then the batch limits are refused with error code "E-SGC-113"
