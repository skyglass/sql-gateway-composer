Feature: exclusive-schema-declarer
  The DBA declares an empty schema on the reference and its subscribers as an exclusive replicable virtual schema, which from then on only the gateway writes, and ends the declaration again; the gateway validates every database and registers the schema on all of them or on none.

  Background:
    Given the DBA created the apply login of reference "rewind-bank" and of its subscriber "rewind-bank-copy"
    And on both databases the DBA created the empty schema "bank", owned by role "bank_owner", whose only member with its privileges is the database's apply login, and granted "teller" SELECT on it
    And Dana, the DBA, is a member of "bank_owner" without its privileges, and is logged in through the gateway on database "rewind-bank"

  @id:scn~statement-intake.exclusive-schema-declarer-declares-an-empty-schema-on-every-database~1
  # Covers: req~create-an-exclusive-replicable-virtual-schema~1
  # Covers: uc~statement-intake.exclusive-schema-declarer~1
  # Needs: at
  Scenario: Declare an empty schema on the reference and a subscriber
    When Dana runs "CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT \"rewind-bank\", \"rewind-bank-copy\""
    Then the statement completes
    And "SHOW GATEWAY SCHEMAS" lists schema "bank" with mode "EXCLUSIVE_REPLICABLE" and databases "rewind-bank: ready, rewind-bank-copy: ready"
    And the declaration records the empty structure version, with an audit row that names Dana

  @id:scn~statement-intake.exclusive-schema-declarer-refuses-a-schema-it-may-not-declare~1
  # Covers: req~create-an-exclusive-replicable-virtual-schema~1
  # Covers: uc~statement-intake.exclusive-schema-declarer~1
  # Needs: at
  Scenario Outline: Refuse a schema that a database does not hold or that the declarer may not declare, and register nothing
    Given <situation>
    When <declarer> runs "CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT \"rewind-bank\", \"rewind-bank-copy\""
    Then the statement is refused with SQLSTATE "42501" and error code "E-SGC-155", whose mitigation names the DBA's step
    And schema "bank" has no declaration and no audit row

    Examples:
      | situation                                               | declarer |
      | the DBA dropped schema "bank" on "rewind-bank-copy"     | Dana     |
      | "teller" is logged in through the gateway               | teller   |

  @id:scn~statement-intake.exclusive-schema-declarer-refuses-what-it-cannot-replicate-exclusively~1
  # Covers: req~create-an-exclusive-replicable-virtual-schema~1
  # Covers: uc~statement-intake.exclusive-schema-declarer~1
  # Needs: at
  Scenario Outline: Refuse a schema that cannot start exclusive, and register nothing
    Given <situation>
    When Dana runs "CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT \"rewind-bank\", \"rewind-bank-copy\""
    Then the statement is refused with SQLSTATE "<sqlstate>" and error code "<code>", naming database "<database>"
    And schema "bank" has no declaration and no audit row

    Examples:
      | situation                                                    | sqlstate | code      | database         |
      | schema "bank" on "rewind-bank" holds table "accounts"        | 55000    | E-SGC-157 | rewind-bank      |
      | the DBA granted "teller" CREATE on schema "bank" on "rewind-bank-copy" | 55000 | E-SGC-158 | rewind-bank-copy |
      | "teller" may SET ROLE "bank_owner" on "rewind-bank"          | 55000    | E-SGC-158 | rewind-bank      |
      | database "rewind-bank-copy" does not answer                  | 08001    | E-SGC-162 | rewind-bank-copy |

  @id:scn~statement-intake.exclusive-schema-declarer-refuses-a-statement-it-cannot-take~1
  # Covers: req~create-an-exclusive-replicable-virtual-schema~1
  # Covers: uc~statement-intake.exclusive-schema-declarer~1
  # Needs: at
  Scenario Outline: Refuse a statement it cannot take, and register nothing
    When Dana runs "<statement>"
    Then the statement is refused with SQLSTATE "<sqlstate>" and error code "<code>"
    And schema "bank" has no declaration and no audit row

    Examples:
      | statement                                                                                                   | sqlstate | code      |
      | CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT \"rewind-bank\", \"elsewhere\"           | 42704    | E-SGC-156 |
      | CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT \"rewind-bank\" WITH TRANSACTION_LOG = 'ICEBERG' | 0A000 | E-SGC-160 |
      | CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT \"rewind-bank\" BASED ON ICEBERG polaris.bank | 0A000 | E-SGC-160 |
      | CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT \"rewind-bank\" BASED ON POSTGRESQL SCHEMA old_bank | 0A000 | E-SGC-160 |
      | DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank                                                                 | 42704    | E-SGC-161 |

  @id:scn~statement-intake.exclusive-schema-declarer-refuses-a-declaration-inside-a-transaction~1
  # Covers: req~create-an-exclusive-replicable-virtual-schema~1
  # Covers: uc~statement-intake.exclusive-schema-declarer~1
  # Needs: at
  Scenario: Refuse a declaration inside a transaction
    When Dana runs "CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT \"rewind-bank\", \"rewind-bank-copy\"" inside a transaction
    Then the statement is refused with SQLSTATE "25001" and error code "E-SGC-30"
    And schema "bank" has no declaration and no audit row

  @id:scn~statement-intake.exclusive-schema-declarer-declares-a-schema-once~1
  # Covers: req~create-an-exclusive-replicable-virtual-schema~1
  # Covers: uc~statement-intake.exclusive-schema-declarer~1
  # Needs: at
  Scenario: Declare a schema once, also when two instances take the statement at the same moment
    Given a second gateway instance serves the same reference
    When Dana runs "CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT \"rewind-bank\", \"rewind-bank-copy\"" through both instances at the same moment
    Then exactly one statement completes
    And the other is refused with SQLSTATE "42P06" and error code "E-SGC-159"
    And schema "bank" has one declaration and one audit row

  @id:scn~statement-intake.exclusive-schema-declarer-refuses-writes-until-the-log-is-written~1
  # Covers: req~create-an-exclusive-replicable-virtual-schema~1
  # Covers: uc~statement-intake.exclusive-schema-declarer~1
  # Needs: at
  Scenario Outline: Refuse a write or a structure change until the schema's log is written, and pass a read
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy"
    When <client> runs "<statement>" through the gateway
    Then <outcome>

    Examples:
      | client | statement                                     | outcome                                                                        |
      | Dana   | CREATE TABLE bank.accounts (id INT PRIMARY KEY) | the statement is refused with error code "E-SGC-20", naming the route "REPLICATE" and the issue "commit-writes-to-the-transaction-log-and-apply-them-to-postgresql" |
      | teller | INSERT INTO bank.accounts VALUES (1)            | the statement is refused with error code "E-SGC-20", naming the route "REPLICATE" and the issue "commit-writes-to-the-transaction-log-and-apply-them-to-postgresql" |
      | teller | SELECT count(*) FROM bank.notes                 | the read passes to "rewind-bank" and answers as PostgreSQL does            |

  @id:scn~statement-intake.exclusive-schema-declarer-marks-a-database-deviating-when-another-login-may-write~1
  # Covers: req~create-an-exclusive-replicable-virtual-schema~1
  # Covers: uc~statement-intake.exclusive-schema-declarer~1
  # Needs: at
  Scenario: Mark a database deviating when another login may write the schema later
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy"
    When the DBA grants "teller" UPDATE on a table of schema "bank" on "rewind-bank-copy"
    And the readiness checks the declarations
    Then "SHOW GATEWAY SCHEMAS" lists schema "bank" with databases "rewind-bank: ready, rewind-bank-copy: deviating"
    And the gateway's readiness is down, naming schema "bank" on "rewind-bank-copy" with error code "E-SGC-158"

  @id:scn~statement-intake.exclusive-schema-declarer-warns-of-a-capture-problem~1
  # Covers: req~create-an-exclusive-replicable-virtual-schema~1
  # Covers: uc~statement-intake.exclusive-schema-declarer~1
  # Needs: at
  Scenario: Warn of a problem of a database's change capture, and declare the schema
    Given database "rewind-bank-copy" has no publication for schema "bank"
    When Dana runs "CREATE EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank USING POSTGRESQL AT \"rewind-bank\", \"rewind-bank-copy\""
    Then the statement completes with warning "W-SGC-163", which names database "rewind-bank-copy" and error code "E-PG-16"

  @id:scn~statement-intake.exclusive-schema-declarer-ends-a-declaration~1
  # Covers: req~create-an-exclusive-replicable-virtual-schema~1
  # Covers: uc~statement-intake.exclusive-schema-declarer~1
  # Needs: at
  Scenario: End a declaration, and leave the schema to the DBA
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy"
    When Dana runs "DROP EXCLUSIVE REPLICABLE VIRTUAL SCHEMA bank"
    Then the statement completes
    And "SHOW GATEWAY SCHEMAS" no longer lists schema "bank", and an audit row names Dana
    And schema "bank" still exists on both databases
