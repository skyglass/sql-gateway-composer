@domain
Feature: Schema Declaration Domain Service
  Decides what a removed declaration statement gets, and what a client sees of the declarations and registrations.

  Background:
    Given a client session of role "teller" on reference "rewind-bank"

  @id:scn~domain-schema-declaration-domain-service_refuses-a-removed-declaration-statement~1
  # Covers: dom~schema-declaration-domain-service~1
  # Needs: at
  Scenario Outline: A Removed Declaration Statement Is Refused, in a Transaction or Not
    Given the session <where>
    When the session sends the removed statement "<statement>"
    Then it is refused with SQLSTATE "0A000" and error code "E-SGC-118", whose mitigation says that a schema needs no declaration

    Examples:
      | statement             | where                      |
      | CREATE GATEWAY SCHEMA | is outside a transaction   |
      | DROP GATEWAY SCHEMA   | is inside a transaction    |

  @id:scn~domain-schema-declaration-domain-service_lists-the-sessions-reference-and-what-its-role-may-use~1
  # Covers: dom~schema-declaration-domain-service~1
  # Needs: at
  Scenario: The Listing Shows Only the Session's Reference, What Its Role May Use, and No Pass-Through Row
    Given these declarations and registrations:
      | schema    | mode         | reference   | declared by | the role may use it |
      | accounts  | BUFFERED     | rewind-bank | teller      | yes                 |
      | ledger    | REPLICABLE   | rewind-bank | teller      | yes                 |
      | vault     | BUFFERED     | rewind-bank | teller      | no                  |
      | warehouse | REPLICABLE   | reference   | teller      | yes                 |
      | savings   | PASS_THROUGH | rewind-bank | teller      | yes                 |
    When the session lists them
    Then it sees the schemas "accounts, ledger"

  @id:scn~domain-schema-declaration-domain-service_names-the-declarer-only-to-itself~1
  # Covers: dom~schema-declaration-domain-service~1
  # Needs: at
  Scenario: The Listing Names Who Declared a Schema Only to That Role
    Given these declarations and registrations:
      | schema   | mode       | reference   | declared by | the role may use it |
      | accounts | BUFFERED   | rewind-bank | teller      | yes                 |
      | ledger   | REPLICABLE | rewind-bank | dba         | yes                 |
    When the session lists them
    Then schema "accounts" is listed as declared by "teller", and schema "ledger" without its declarer

  @id:scn~domain-schema-declaration-domain-service_refuses-a-listing-inside-a-transaction~1
  # Covers: dom~schema-declaration-domain-service~1
  # Needs: at
  Scenario: A Listing Inside a Transaction Is Refused
    Given the session is inside a transaction
    When the session lists the declarations and registrations
    Then it is refused with SQLSTATE "25001" and error code "E-SGC-30"

  @id:scn~domain-schema-declaration-domain-service_declares-an-exclusive-schema-when-every-database-is-fit~1
  # Covers: dom~schema-declaration-domain-service~1
  # Needs: at
  Scenario: An Exclusive Schema Is Declared Only When Every Database Is Fit, Each Ready
    Given the inspection found on "rewind-bank" and "rewind-bank-copy" the empty schema "bank", the declarer a member of its owner role, and no other writer
    When the session declares "bank" exclusive replicable on "rewind-bank" and "rewind-bank-copy"
    Then "bank" is declared with mode "EXCLUSIVE_REPLICABLE", "rewind-bank" ready and "rewind-bank-copy" ready

  @id:scn~domain-schema-declaration-domain-service_refuses-the-first-unfit-database~1
  # Covers: dom~schema-declaration-domain-service~1
  # Needs: at
  Scenario Outline: The First Unfit Database, in the Statement's Order, Refuses the Declaration
    Given the inspection found on "rewind-bank" the empty schema "bank", the declarer a member of its owner role, and no other writer
    And the inspection found on "rewind-bank-copy" <finding>
    When the session declares "bank" exclusive replicable on "rewind-bank" and "rewind-bank-copy"
    Then it is refused with SQLSTATE "<sqlstate>" and error code "<code>", naming database "rewind-bank-copy"
    And nothing is declared

    Examples:
      | finding                                                   | sqlstate | code      |
      | no answer                                                 | 08001    | E-SGC-162 |
      | no schema "bank"                                          | 42501    | E-SGC-155 |
      | the schema "bank", the declarer no member of its owner role | 42501  | E-SGC-155 |
      | the schema "bank" with 1 table                            | 55000    | E-SGC-157 |
      | the schema "bank" and the other writer "teller"           | 55000    | E-SGC-158 |

  @id:scn~domain-schema-declaration-domain-service_refuses-a-declaration-before-inspecting~1
  # Covers: dom~schema-declaration-domain-service~1
  # Needs: at
  Scenario Outline: A Declaration Is Refused Before Any Database Is Inspected
    Given <situation>
    When the session declares "bank" exclusive replicable <databases>
    Then it is refused with SQLSTATE "<sqlstate>" and error code "<code>"

    Examples:
      | situation                               | databases                                             | sqlstate | code      |
      | the session is inside a transaction     | on "rewind-bank"                                      | 25001    | E-SGC-30  |
      | the session is outside a transaction    | on "rewind-bank", "elsewhere"                         | 42704    | E-SGC-156 |
      | the session is outside a transaction    | on "rewind-bank" with the transaction log "ICEBERG"   | 0A000    | E-SGC-160 |
      | "bank" is declared exclusive replicable | on "rewind-bank"                                      | 42P06    | E-SGC-159 |

  @id:scn~domain-schema-declaration-domain-service_warns-of-each-capture-problem~1
  # Covers: dom~schema-declaration-domain-service~1
  # Needs: at
  Scenario: Each Problem of a Database's Change Capture Is a Warning, Not a Refusal
    Given the inspection found on "rewind-bank" the empty schema "bank", the declarer a member of its owner role, no other writer, and the capture problem "E-PG-16"
    When the session declares "bank" exclusive replicable on "rewind-bank"
    Then "bank" is declared with "rewind-bank" ready
    And the answer carries warning "W-SGC-163", naming database "rewind-bank" and error code "E-PG-16"

  @id:scn~domain-schema-declaration-domain-service_states-each-database-of-a-declared-schema~1
  # Covers: dom~schema-declaration-domain-service~1
  # Needs: at
  Scenario Outline: A Declared Schema's Database Is Ready, Unreachable, or Deviating
    Given "bank" is declared exclusive replicable on "rewind-bank"
    When the inspection of "rewind-bank" finds <finding>
    Then "rewind-bank" is <state>

    Examples:
      | finding                                  | state       |
      | no other writer                          | ready       |
      | no answer                                | unreachable |
      | the other writer "teller"                | deviating   |

  @id:scn~domain-schema-declaration-domain-service_refuses-to-end-an-undeclared-schema~1
  # Covers: dom~schema-declaration-domain-service~1
  # Needs: at
  Scenario: Ending a Schema That Is Not Declared Is Refused
    When the session ends the exclusive declaration of "bank", which is not declared
    Then it is refused with SQLSTATE "42704" and error code "E-SGC-161"
