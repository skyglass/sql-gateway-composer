Feature: replicated-write-pinner
  The gateway decides once, at intake, every value of a write into an exclusive replicable virtual schema that would differ per database, keeps it in a typed slot, refuses what it cannot keep the same, and shows a client the rewrite before it writes.

  Background:
    Given Dana declared the empty schema "bank" exclusive replicable on "rewind-bank" and "rewind-bank-copy", as the user guide shows
    And on both databases table "bank.transfers" has the columns "id uuid, amount numeric, booked_at timestamptz, booked_by text, number bigint", and sequence "bank.transfer_numbers" exists
    And on both databases role "bank_writer" holds INSERT, UPDATE, and SELECT on "bank.transfers", and teller is its member without its privileges
    And teller is logged in through the gateway on database "rewind-bank"

  @id:scn~statement-intake.replicated-write-pinner-previews-the-pinned-values-of-a-write~1
  # Covers: req~keep-replicated-writes-the-same-on-every-database~1
  # Covers: uc~statement-intake.replicated-write-pinner~1
  # Needs: at
  Scenario Outline: Preview a write with the slot of each value the gateway decides
    When teller writes "/* sgc: preview */ <write>"
    Then the preview answers route "REPLICATE", no refusal, the rewritten statement "<rewritten>", and the pinned values "<pinned>"
    And nothing was run on either database and no refusal was counted

    Examples:
      | write                                                                                                | rewritten                                                                                   | pinned                                                    |
      | INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), 10, now())             | INSERT INTO bank.transfers (id, amount, booked_at) VALUES ($1, 10, $2)                      | $1 gen_random_uuid(), $2 now()                            |
      | INSERT INTO bank.transfers (id, amount) VALUES ('7c1f0e0a-0000-4000-8000-000000000001', random())     | INSERT INTO bank.transfers (id, amount) VALUES ('7c1f0e0a-0000-4000-8000-000000000001', $1) | $1 random()                                               |
      | INSERT INTO bank.transfers (id, number) VALUES (gen_random_uuid(), nextval('bank.transfer_numbers')) | INSERT INTO bank.transfers (id, number) VALUES ($1, $2)                                     | $1 gen_random_uuid(), $2 nextval('bank.transfer_numbers') |

  @id:scn~statement-intake.replicated-write-pinner-gives-every-clock-of-a-transaction-one-instant~1
  # Covers: req~keep-replicated-writes-the-same-on-every-database~1
  # Covers: uc~statement-intake.replicated-write-pinner~1
  # Needs: at
  Scenario: Give every clock function of a transaction the one slot of its acceptance time
    When teller writes "/* sgc: preview */ INSERT INTO bank.transfers (id, booked_at) VALUES ('7c1f0e0a-0000-4000-8000-000000000002', now()), ('7c1f0e0a-0000-4000-8000-000000000003', statement_timestamp())"
    Then the rewritten statement uses the slot "$1" for both clock functions, and the pinned values are "$1 now(), statement_timestamp()"

  @id:scn~statement-intake.replicated-write-pinner-pins-the-sessions-values-and-settings~1
  # Covers: req~keep-replicated-writes-the-same-on-every-database~1
  # Covers: uc~statement-intake.replicated-write-pinner~1
  # Needs: at
  Scenario: Pin the values a write reads from its session to the client's own
    When teller writes "/* sgc: preview */ INSERT INTO bank.transfers (id, booked_by) VALUES (gen_random_uuid(), current_user)"
    Then the pinned values are "$1 gen_random_uuid(), $2 current_user = teller"
    And the preview lists the session's settings "TimeZone", "DateStyle", and "IntervalStyle" with teller's values

  @id:scn~statement-intake.replicated-write-pinner-refuses-what-it-cannot-keep-the-same~1
  # Covers: req~keep-replicated-writes-the-same-on-every-database~1
  # Covers: uc~statement-intake.replicated-write-pinner~1
  # Needs: at
  Scenario Outline: Refuse a write that cannot be kept the same, keep nothing, and count the refusal by its rule
    When teller writes "<write>"
    Then the statement is refused with SQLSTATE "<state>" and error code "<code>", whose mitigation names what to write instead
    And nothing was run on either database
    And the refusal is counted with the rule "<code>" and logged with the gateway's version

    Examples:
      | write                                                                                         | state | code      |
      | INSERT INTO bank.transfers (id, amount) SELECT gen_random_uuid(), amount FROM bank.transfers  | 0A000 | E-PG-18   |
      | UPDATE bank.transfers SET amount = random() WHERE amount > 0                                  | 0A000 | E-PG-18   |
      | INSERT INTO bank.transfers (id, booked_at) VALUES (gen_random_uuid(), clock_timestamp())      | 0A000 | E-PG-19   |
      | INSERT INTO bank.transfers (id, booked_by) VALUES (gen_random_uuid(), timeofday())            | 0A000 | E-PG-19   |
      | INSERT INTO bank.transfers (id, booked_by) VALUES (gen_random_uuid(), txid_current()::text)   | 0A000 | E-PG-20   |
      | INSERT INTO bank.transfers (id, booked_by) SELECT id, name FROM public.tellers               | 0A000 | E-SGC-164 |

  @id:scn~statement-intake.replicated-write-pinner-lets-a-pinnable-write-wait-for-the-log~1
  # Covers: req~keep-replicated-writes-the-same-on-every-database~1
  # Covers: uc~statement-intake.replicated-write-pinner~1
  # Needs: at
  Scenario: A write the gateway can keep the same still waits for the transaction log
    When teller writes "INSERT INTO bank.transfers (id, amount, booked_at) VALUES (gen_random_uuid(), 10, now())"
    Then the statement is refused with the error code that says the schema's transaction log is not written yet
    And nothing was run on either database

  @id:scn~statement-intake.replicated-write-pinner-refuses-a-preview-the-write-would-not-pass~1
  # Covers: req~keep-replicated-writes-the-same-on-every-database~1
  # Covers: uc~statement-intake.replicated-write-pinner~1
  # Needs: at
  Scenario: A preview is refused when the write itself would be, and shows nothing more
    Given auditor, who is no member of "bank_writer", is logged in through the gateway on database "rewind-bank"
    When auditor writes "/* sgc: preview */ INSERT INTO bank.transfers (id) VALUES (gen_random_uuid())"
    Then the statement is refused with SQLSTATE "42501" and error code "E-SGC-166", whose mitigation asks the DBA for the membership
    And auditor's write "INSERT INTO bank.transfers (id) VALUES (gen_random_uuid())" is refused the same way
