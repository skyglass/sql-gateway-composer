Feature: statement-router
  The gateway must send every write and every statement of an explicit transaction to the reference, and may send a read-only statement outside a transaction to a subscriber that has applied at least the session's read floor, so that reads scale out while every client still reads its own writes and never sees time go backwards, also after its driver reconnects to another gateway instance; when no subscriber is caught up, or a statement cannot be proven read-only, it goes to the reference. Every answer of a read names its read boundary, and a session may limit the lag it accepts.

  Background:
    Given schema "bank" is declared exclusive replicable on "rewind-bank" and "rewind-bank-copy" with table "bank.transfers"

  @id:scn~statement-intake.statement-router-sends-a-read-to-a-caught-up-subscriber~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  # Needs: at
  Scenario: Send a read to a caught-up subscriber
    Given the teller is logged in to the gateway through sgc-jdbc with a token
    And both databases applied the teller's three transfers
    When the teller reads the transfers outside a transaction
    Then the read runs on "rewind-bank-copy"

  @id:scn~statement-intake.statement-router-reads-its-own-write~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  # Needs: at
  Scenario: Read its own write
    Given the teller is logged in to the gateway through sgc-jdbc with a token
    And both databases applied the teller's three transfers
    And "rewind-bank-copy" applies nothing more for now
    When the teller writes a transfer through sgc-jdbc and reads the transfers
    Then the read runs on "rewind-bank" and includes the new transfer
    And its answer names the read boundary of the new transfer

  @id:scn~statement-intake.statement-router-sends-writes-and-transactions-to-the-reference~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  # Needs: at
  Scenario: Send writes and transactions to the reference
    Given the teller is logged in to the gateway through sgc-jdbc with a token
    And both databases applied the teller's three transfers
    When the teller reads the transfers inside an explicit transaction
    Then the read runs on "rewind-bank"

  @id:scn~statement-intake.statement-router-reads-from-a-caught-up-subscriber-of-an-exclusive-schema~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  # Needs: at
  Scenario: Read from a caught-up subscriber, and name the read boundary
    Given the teller is logged in to the gateway through sgc-jdbc with a token
    And both databases applied the teller's three transfers
    When the teller reads the transfers outside a transaction
    Then the read runs on "rewind-bank-copy"
    And its answer names the read boundary of the last transfer

  @id:scn~statement-intake.statement-router-reads-a-password-session-from-a-caught-up-subscriber~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  # Needs: at
  Scenario: Read a password session of sgc-jdbc from a caught-up subscriber
    Given the teller is logged in to the gateway through sgc-jdbc with a password
    And both databases applied the teller's three transfers
    When the teller reads the transfers outside a transaction
    Then the read runs on "rewind-bank-copy"
    And its answer names the read boundary of the last transfer

  @id:scn~statement-intake.statement-router-reads-again-on-the-reference-when-the-subscriber-refuses-the-role~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  # Needs: at
  Scenario: Read again on the reference when the subscriber refuses the role
    Given the teller is logged in to the gateway through sgc-jdbc with a token
    And both databases applied the teller's three transfers
    And the DBA revoked the teller's SELECT on "bank.transfers" of "rewind-bank-copy"
    When the teller reads the transfers outside a transaction
    Then the read runs on "rewind-bank"
    And the gateway logs one warning "W-SGC-186" with a mitigation that names "rewind-bank-copy" and the teller's role

  @id:scn~statement-intake.statement-router-takes-a-restored-database-for-what-it-holds~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  # Needs: at
  Scenario: Take a database restored from a backup for the position it holds
    Given the teller is logged in to the gateway through sgc-jdbc with a token
    And the teller's last read named the read boundary of the last of 6 transfers
    And the DBA restored "rewind-bank-copy" to its backup from before the last 3 transfers, before the apply catches it up
    When the teller reads the transfers outside a transaction
    Then the read runs on "rewind-bank"
    And its answer names the read boundary of the last transfer

  @id:scn~statement-intake.statement-router-never-reads-behind-the-sessions-last-read~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  # Needs: at
  Scenario: Never answer from a database behind the session's last read
    Given the teller is logged in to the gateway through sgc-jdbc with a token
    And the teller's last read named the read boundary of the last of 5 transfers
    And the DBA restored "rewind-bank-copy" to its backup from before the last transfer, before the apply catches it up
    When the teller reads the transfers outside a transaction
    Then the read runs on "rewind-bank"
    And its answer names the read boundary of the last transfer

  @id:scn~statement-intake.statement-router-refuses-a-read-past-its-wait-for-the-accepted-lag~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  # Needs: at
  Scenario: Refuse a read that no database can serve within its accepted lag, once its wait ends
    Given the teller is logged in to the gateway through sgc-jdbc with a token and "maxReadLagTransactions" 0
    And both databases applied the teller's three transfers
    And the apply of both databases is held after an asynchronous transfer
    When the teller reads the transfers outside a transaction
    Then the read is refused with SQLSTATE "55000" and the error code "E-SGC-187" after "sgc.gateway.intake.read-position-wait"

  @id:scn~statement-intake.statement-router-reads-again-on-the-reference-when-the-subscriber-fails-before-the-first-row~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  # Needs: at
  Scenario: Read again on the reference when the subscriber fails before the first row
    Given the teller is logged in to the gateway through sgc-jdbc with a token
    And both databases applied the teller's three transfers
    And "rewind-bank-copy" ends the teller's next read before its first row
    When the teller reads the transfers outside a transaction
    Then the read runs on "rewind-bank"
    And its answer names the read boundary of the last transfer

  @id:scn~statement-intake.statement-router-keeps-the-reads-of-postgresqls-own-driver-on-the-reference~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  # Needs: at
  Scenario: Keep the reads of PostgreSQL's own driver on the reference
    Given both databases applied the teller's three transfers
    When the teller reads the transfers through PostgreSQL's own driver
    Then the read runs on "rewind-bank"

  @id:scn~statement-intake.statement-router-keeps-the-read-floor-across-a-reconnect~1
  # Covers: req~route-reads-to-subscribers-and-writes-to-the-reference~1
  # Covers: uc~statement-intake.statement-router~1
  # Needs: at
  Scenario: Keep the read floor when sgc-jdbc reconnects to another instance
    Given the teller is logged in to the gateway through sgc-jdbc with a token, on two gateway instances
    And the teller's last read named the read boundary of the last of 5 transfers
    And the DBA restored "rewind-bank-copy" to its backup from before the last transfer, before the apply catches it up
    When the teller's gateway instance stops and the teller reads the transfers through the other one
    Then the read runs on "rewind-bank"
    And its answer names the read boundary of the last transfer
