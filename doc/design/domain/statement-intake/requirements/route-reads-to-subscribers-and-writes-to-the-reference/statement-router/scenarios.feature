Feature: statement-router
  The gateway must send every write and every statement of an explicit transaction to the reference, and may send a read-only statement outside a transaction to a subscriber that has applied at least the session's read floor, so that reads scale out while every client still reads its own writes and never sees time go backwards; when no subscriber is caught up, or a statement cannot be proven read-only, it goes to the reference. Every answer of a read names its read boundary, and a session may limit the lag it accepts.

  @pending @id:scn~statement-intake.statement-router-sends-a-read-to-a-caught-up-subscriber~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  Scenario: Send a read to a caught-up subscriber
    Given subscriber "replica-1" has applied every transaction
    When the analyst runs a "SELECT" outside a transaction through the gateway
    Then it runs on "replica-1"

  @pending @id:scn~statement-intake.statement-router-reads-its-own-write~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  Scenario: Read its own write
    Given the client application has just saved account "acc-42" and "replica-1" has not applied it yet
    When the same session reads account "acc-42"
    Then the read runs on the reference and returns the new balance

  @pending @id:scn~statement-intake.statement-router-sends-writes-and-transactions-to-the-reference~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  Scenario: Send writes and transactions to the reference
    When a session runs a "SELECT" inside an explicit transaction, or a statement that is not proven read-only
    Then it runs on the reference

  @pending @id:scn~statement-intake.statement-router-reads-from-a-caught-up-subscriber-of-an-exclusive-schema~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  Scenario: Read from a caught-up subscriber, and name the read boundary
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And Ben is logged in to the gateway through sgc-jdbc with a token, and both databases applied position 3
    When Ben reads the transfers outside a transaction
    Then the read runs on "rewind-bank-copy"
    And its answer names the read boundary 3

  @pending @id:scn~statement-intake.statement-router-reads-a-password-session-from-the-reference~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  Scenario: Read a password session from the reference
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And Ben is logged in to the gateway through sgc-jdbc with a password, and both databases applied position 3
    When Ben reads the transfers outside a transaction
    Then the read runs on "rewind-bank"
    And its answer names the read boundary 3

  @pending @id:scn~statement-intake.statement-router-reads-again-on-the-reference-when-the-subscriber-refuses-the-role~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  Scenario: Read again on the reference when the subscriber refuses the role
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And Ben is logged in to the gateway through sgc-jdbc with a token, and both databases applied position 3
    And the DBA did not grant Ben's role SELECT on "bank.transfers" of "rewind-bank-copy"
    When Ben reads the transfers outside a transaction
    Then the read runs on "rewind-bank" and is answered
    And the gateway logs one warning with a mitigation that names "rewind-bank-copy" and Ben's role

  @pending @id:scn~statement-intake.statement-router-takes-a-restored-database-for-what-it-holds~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  Scenario: Take a database restored from a backup for the position it holds
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And Ben is logged in to the gateway through sgc-jdbc with a token, and both databases applied position 6
    And the DBA restored "rewind-bank-copy" to its backup at position 3, before the apply catches it up
    When Ben reads the transfers outside a transaction with his read floor at 6
    Then the read runs on "rewind-bank"
    And its answer names the read boundary 6

  @pending @id:scn~statement-intake.statement-router-never-reads-behind-the-sessions-last-read~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  Scenario: Never answer from a database behind the session's last read
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And Ben is logged in to the gateway through sgc-jdbc with a token
    And Ben's last read named the read boundary 5, and "rewind-bank-copy" has applied position 4
    When Ben reads the transfers outside a transaction
    Then the read runs on "rewind-bank"
    And its answer names a read boundary of at least 5

  @pending @id:scn~statement-intake.statement-router-refuses-a-read-past-its-wait-for-the-accepted-lag~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  Scenario: Refuse a read that no database can serve within its accepted lag, once its wait ends
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And Ben is logged in to the gateway through sgc-jdbc with a token, with "maxReadLagTransactions" 0
    And the apply of every database is held after a new transfer
    When Ben reads the transfers outside a transaction
    Then the read waits "sgc.gateway.intake.read-position-wait" and is refused with a warning code and a mitigation
    And no answer comes from a database behind the log

  @pending @id:scn~statement-intake.statement-router-reads-again-on-the-reference-when-the-subscriber-fails-before-the-first-row~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  Scenario: Read again on the reference when the subscriber fails before the first row
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And Ben is logged in to the gateway through sgc-jdbc with a token, and both databases applied position 3
    And "rewind-bank-copy" ends Ben's read before its first row
    When Ben reads the transfers outside a transaction
    Then the read is answered from "rewind-bank" with the read boundary 3

  @pending @id:scn~statement-intake.statement-router-keeps-the-reads-of-postgresqls-own-driver-on-the-reference~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  Scenario: Keep the reads of PostgreSQL's own driver on the reference
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"
    And Ben is logged in through PostgreSQL's own driver with a token, and both databases applied position 3
    When Ben reads the transfers outside a transaction
    Then the read runs on "rewind-bank"

