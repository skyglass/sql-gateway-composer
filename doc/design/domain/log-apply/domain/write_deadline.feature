@domain
Feature: Write Deadline
  Decides whether an asynchronous write may still be applied.

  @id:scn~domain-write-deadline_passes-after-the-acceptance-time-plus-the-duration~1
  # Covers: dom~write-deadline~1
  # Needs: at
  Scenario Outline: A Deadline Passes After the Acceptance Time Plus Its Duration
    Given a write accepted at 12:00:00.000 with the deadline "<deadline>"
    When the apply starts at <applied>
    Then the write is <decision>

    Examples:
      | deadline | applied      | decision                                                              |
      | 5 s      | 12:00:04.999 | applied                                                               |
      | 5 s      | 12:00:05.000 | applied                                                               |
      | 5 s      | 12:00:05.001 | kept as a dead letter with SQLSTATE "57014" and error code "W-SGC-139" |
      |          | 13:00:00.000 | applied                                                               |

  @id:scn~domain-write-deadline_names-the-dead-letter-of-a-deadline-that-passes-before-its-turn~1
  # Covers: dom~write-deadline~1
  # Needs: at
  Scenario: A Deadline That Passes While Its Batch Waits Keeps the Write as a Dead Letter at Its Turn
    Given a write accepted at 12:00:00.000 with the deadline "5 s"
    When the apply starts at 12:00:04.000 and the write's turn comes after its deadline
    Then the write is kept at its turn as a dead letter with SQLSTATE "57014" and error code "W-SGC-139"
