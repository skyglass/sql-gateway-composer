@domain
Feature: Read Floor
  The lowest position a session's next read of an exclusive replicable virtual schema may come from.

  @id:scn~domain-read-floor_starts-at-zero~1
  # Covers: dom~read-floor~1
  # Needs: at
  Scenario: A New Session Reads From Any Position
    Given a new session
    Then its read floor is 0

  @id:scn~domain-read-floor_rises-with-a-write-and-a-read~1
  # Covers: dom~read-floor~1
  # Needs: at
  Scenario: A Write and a Read Raise the Floor
    Given a new session
    When the session's write is at position 4
    And its next read names the read boundary 6
    Then its read floor is 6

  @id:scn~domain-read-floor_never-falls~1
  # Covers: dom~read-floor~1
  # Needs: at
  Scenario: A Lower Position Never Lowers the Floor
    Given a session whose read floor is 6
    When its next read names the read boundary 5
    Then its read floor is 6

  @id:scn~domain-read-floor_admits-a-database-at-or-past-the-floor~1
  # Covers: dom~read-floor~1
  # Needs: at
  Scenario: A Database at or Past the Floor Admits a Read
    Given a session whose read floor is 6
    Then a database at position 6 admits its read
    And a database at position 5 does not

  @id:scn~domain-read-floor_admits-only-within-the-accepted-lag~1
  # Covers: dom~read-floor~1
  # Needs: at
  Scenario: A Database Admits a Read Only Within the Accepted Lag
    Given a session whose read floor is 0 and whose accepted lag is 2 transactions
    And the log head is at position 10
    Then a database at position 8 admits its read
    And a database at position 7 does not

  @id:scn~domain-read-floor_accepts-any-lag-without-a-limit~1
  # Covers: dom~read-floor~1
  # Needs: at
  Scenario: A Session Without an Accepted Lag Accepts Any Lag
    Given a session whose read floor is 0 and that has no accepted lag
    And the log head is at position 10
    Then a database at position 0 admits its read
