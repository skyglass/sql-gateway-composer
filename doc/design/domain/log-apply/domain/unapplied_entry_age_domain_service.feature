@domain
Feature: Unapplied Entry Age Domain Service
  Warns once of a schema whose oldest unapplied log transaction has waited longer than the limit.

  @id:scn~domain-unapplied-entry-age-domain-service_warns-once-while-the-age-stays-over-the-limit~1
  # Covers: dom~unapplied-entry-age-domain-service~1
  # Needs: at
  Scenario: A Schema Over the Age Limit Is Warned of Once While It Stays Over
    Given the age limit of 60 seconds
    When schema "transfers" is measured at 30, 61, 90, and 120 seconds
    Then schema "transfers" is warned of 1 time, at 61 seconds

  @id:scn~domain-unapplied-entry-age-domain-service_warns-again-after-the-age-came-back~1
  # Covers: dom~unapplied-entry-age-domain-service~1
  # Needs: at
  Scenario: A Schema Is Warned of Again Only After Its Age Came Back Within the Limit
    Given the age limit of 60 seconds
    When schema "transfers" is measured at 61, 0, and 75 seconds
    Then schema "transfers" is warned of 2 times, at 61 and 75 seconds

  @id:scn~domain-unapplied-entry-age-domain-service_refuses-a-limit-that-is-not-positive~1
  # Covers: dom~unapplied-entry-age-domain-service~1
  # Needs: at
  Scenario: An Age Limit That Is Not Positive Is Refused
    When the age limit of 0 seconds is set
    Then the age limit is refused with error code "E-SGC-179"
