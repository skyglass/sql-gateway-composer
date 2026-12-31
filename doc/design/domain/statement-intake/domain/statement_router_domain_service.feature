@domain
Feature: Statement Router Domain Service
  Decides the route of one analyzed statement from the configurations of the schemas it names.

  Background:
    Given schema "accounts" is pass-through on reference "bank"
    And schema "transfers" is buffered on reference "bank"
    And schema "ledger" is replicable on reference "bank"
    And schema "archive" is pass-through on reference "warehouse"
    And the default reference is "reference"

  @id:scn~domain-statement-router-domain-service_passes-a-write-on-a-pass-through-schema-to-its-reference~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Write on a Pass-Through Schema Passes Through to Its Reference
    When a "WRITE" naming "accounts.account" is routed on session schema "public"
    Then it passes through to reference "bank"

  @id:scn~domain-statement-router-domain-service_passes-a-read-through-whatever-the-mode~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario Outline: A Read Passes Through to Its Reference, Whatever the Mode
    When a "READ" naming "<relation>" is routed on session schema "public"
    Then it passes through to reference "bank"

    Examples:
      | relation           |
      | transfers.transfer |
      | ledger.entry       |

  @id:scn~domain-statement-router-domain-service_refuses-the-route-of-a-mode-without-its-path~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario Outline: A Write on a Replicable Schema Is Refused Until Its Path Exists
    When a "<kind>" naming "<relation>" is routed on session schema "public"
    Then it is refused with error code "E-SGC-20" naming the route "<route>" and the issue "<issue>"

    Examples:
      | kind  | relation     | route     | issue                                                  |
      | WRITE | ledger.entry | REPLICATE | replicate-a-replicable-schema-to-a-subscriber-database |
      | DDL   | ledger.entry | REPLICATE | replicate-a-replicable-schema-to-a-subscriber-database |

  @id:scn~domain-statement-router-domain-service_buffers-an-asynchronous-write-on-a-schema-that-is-not-replicable~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario Outline: An Asynchronous Write Takes the Buffer Route on Any Schema That Is Not Replicable
    When an asynchronous "WRITE" naming "<relation>" is routed on session schema "public"
    Then it takes the route "BUFFER" to reference "bank"

    Examples:
      | relation           |
      | transfers.transfer |
      | accounts.account   |

  @id:scn~domain-statement-router-domain-service_passes-a-synchronous-write-on-a-buffered-schema-through~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Write Without the Asynchronous Mode Passes Through, Also on a Buffered Schema
    When a "WRITE" naming "transfers.transfer" is routed on session schema "public"
    Then it passes through to reference "bank"

  @id:scn~domain-statement-router-domain-service_never-buffers-a-replicable-schema~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: An Asynchronous Write on a Replicable Schema Takes the Replicate Route, Never the Buffer
    When an asynchronous "WRITE" naming "ledger.entry" is routed on session schema "public"
    Then it is refused with error code "E-SGC-20" naming the route "REPLICATE" and the issue "replicate-a-replicable-schema-to-a-subscriber-database"

  @id:scn~domain-statement-router-domain-service_takes-the-mode-of-any-non-pass-through-schema~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Write Naming a Pass-Through and a Replicable Schema Takes the Replicable Route
    When a "WRITE" naming "accounts.account, ledger.entry" is routed on session schema "public"
    Then it is refused with error code "E-SGC-20" naming the route "REPLICATE" and the issue "replicate-a-replicable-schema-to-a-subscriber-database"

  @id:scn~domain-statement-router-domain-service_resolves-an-unqualified-name-in-the-session-schema~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Name Without a Schema Belongs to the Session's Schema
    When a "WRITE" naming "entry" is routed on session schema "ledger"
    Then it is refused with error code "E-SGC-20" naming the route "REPLICATE" and the issue "replicate-a-replicable-schema-to-a-subscriber-database"

  @id:scn~domain-statement-router-domain-service_passes-an-unconfigured-schema-to-the-default-reference~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Schema Without a Configuration Passes Through to the Default Reference
    When a "WRITE" naming "reporting.daily_balance" is routed on session schema "public"
    Then it passes through to reference "reference"

  @id:scn~domain-statement-router-domain-service_routes-an-unrecognized-statement-as-a-write-on-the-session-schema~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Statement Outside the Grammar Is a Write on the Session's Schema
    When an "UNRECOGNIZED" statement is routed on session schema "ledger"
    Then it is refused with error code "E-SGC-20" naming the route "REPLICATE" and the issue "replicate-a-replicable-schema-to-a-subscriber-database"

  @id:scn~domain-statement-router-domain-service_sends-a-session-statement-to-the-session-schemas-reference~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Session Statement Goes to the Session Schema's Reference, Whatever the Mode
    When a "SESSION" statement is routed on session schema "transfers"
    Then it passes through to reference "bank"

  @id:scn~domain-statement-router-domain-service_refuses-schemas-on-two-references~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Statement Naming Schemas on Two References Is Refused
    When a "READ" naming "accounts.account, archive.account" is routed on session schema "public"
    Then it is refused with error code "E-SGC-21" naming the references "bank, warehouse"

  @id:scn~domain-statement-router-domain-service_gives-an-unconfigured-schema-the-sessions-reference~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Client Session's Schema Without a Configuration Belongs to the Session's Reference
    When a "WRITE" naming "reporting.daily_balance" is routed in a session on reference "warehouse" and schema "public"
    Then it passes through to reference "warehouse"

  @id:scn~domain-statement-router-domain-service_refuses-a-statement-on-another-reference-than-the-sessions~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Client Session's Statement on Another Reference Is Refused
    When a "READ" naming "archive.account" is routed in a session on reference "bank" and schema "public"
    Then it is refused with error code "E-SGC-28" naming reference "warehouse" and the session's reference "bank"

  @id:scn~domain-statement-router-domain-service_refuses-a-write-to-an-exclusive-schema-until-its-log-is-written~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario Outline: A Write or a Structure Change of an Exclusive Replicable Schema Goes to Its Log, and a Read Passes
    Given schema "bank" is exclusive replicable on reference "bank"
    When <mode> "<kind>" naming "bank.accounts" is routed on session schema "public"
    Then <outcome>

    Examples:
      | mode            | kind  | outcome                                                                                                                         |
      | a               | WRITE | it takes the route "REPLICATE" to reference "bank"                                                                              |
      | an asynchronous | WRITE | it takes the route "REPLICATE" to reference "bank"                                                                              |
      | a               | DDL   | it takes the route "REPLICATE" to reference "bank"                                                                              |
      | a               | READ  | it passes through to reference "bank"                                                                                           |

  @id:scn~domain-statement-router-domain-service_refuses-a-statement-outside-the-grammar-on-an-exclusive-schema~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Statement Outside the Grammar on an Exclusive Replicable Schema Is Refused Until Its Path Exists
    Given schema "bank" is exclusive replicable on reference "bank"
    When an "UNRECOGNIZED" statement is routed on session schema "bank"
    Then it is refused with error code "E-SGC-20" naming the route "REPLICATE" and the issue "accept-functions-and-triggers-in-an-exclusive-replicable-virtual-schema"

  @id:scn~domain-statement-router-domain-service_reads-a-repeatable-login-from-the-subscribers-first~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Read of a Repeatable Login Tries the Subscribers First, Then the Reference
    Given schema "bank" is exclusive replicable on reference "bank-ref" with subscribers "copy-1" and "copy-2"
    When a read of "bank.transfers" comes from a session of the gateway's protocol whose login can be opened again
    Then it tries "copy-1", "copy-2", and then "bank-ref"

  @id:scn~domain-statement-router-domain-service_reads-any-other-login-from-the-reference~1
  # Covers: dom~statement-router-domain-service~1
  # Needs: at
  Scenario: A Read of Any Other Session Goes to the Reference
    Given schema "bank" is exclusive replicable on reference "bank-ref" with subscribers "copy-1" and "copy-2"
    When a read of "bank.transfers" comes from a session whose login cannot be opened again, or from PostgreSQL's own driver
    Then it tries only "bank-ref"

