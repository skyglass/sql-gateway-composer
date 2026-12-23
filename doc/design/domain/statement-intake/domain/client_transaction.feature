@domain
Feature: Client Transaction
  Keeps the write mode, the asynchronous writes, and the settings of one client session's open transaction.

  @id:scn~domain-client-transaction_the-first-write-chooses-the-mode~1
  # Covers: dom~client-transaction~1
  # Needs: at
  Scenario: The First Write Chooses the Mode, and a Write With the Other Mode Fails the Transaction
    Given a client transaction whose first write is "ASYNCHRONOUS"
    When the client transaction takes a "SYNCHRONOUS" write
    Then the client transaction refuses it with SQLSTATE "25000" and error code "E-SGC-94"
    And the client transaction refuses its next statements with SQLSTATE "25P02" and error code "E-SGC-109"

  @id:scn~domain-client-transaction_chooses-the-mode-and-key-of-a-write~1
  # Covers: dom~client-transaction~1
  # Needs: at
  Scenario Outline: A Write's Mode Comes From Its Marker, Its Transaction, or the Session's Settings
    Given a client session that ran "<settings>"
    When the client transaction reads the write "<statement>"
    Then the write is "<mode>" with the idempotency key "<key>"

    Examples:
      | settings                                                                       | statement                            | mode         | key      |
      | SET sgc.write_mode = 'async'                                                   | INSERT INTO t VALUES (1)             | ASYNCHRONOUS |          |
      | SET sgc.write_mode = 'async'                                                   | /* sgc: sync */ INSERT INTO t VALUES (1) | SYNCHRONOUS |       |
      | SET LOCAL sgc.write_mode TO async; SET LOCAL sgc.idempotency_key = 'pay-4712'  | INSERT INTO t VALUES (1)             | ASYNCHRONOUS | pay-4712 |
      | SET sgc.write_mode = 'async'; RESET sgc.write_mode                             | INSERT INTO t VALUES (1)             | SYNCHRONOUS  |          |
      | SET LOCAL sgc.idempotency_key = 'pay-4712'                                     | /* sgc: async key='pay-4711' */ INSERT INTO t VALUES (1) | ASYNCHRONOUS | pay-4711 |

  @id:scn~domain-client-transaction_holds-writes-into-one-schema~1
  # Covers: dom~client-transaction~1
  # Needs: at
  Scenario: An Asynchronous Transaction Holds Its Writes, All Into One Schema
    Given a client transaction holding an asynchronous write into "transfers"
    When the client transaction holds an asynchronous write into "transfers"
    And the client transaction holds an asynchronous write into "accounts"
    Then the client transaction holds 2 writes into "transfers"
    And the client transaction refused the last with SQLSTATE "0A000" and error code "E-SGC-110"

  @id:scn~domain-client-transaction_keeps-log-writes-and-direct-writes-apart~1
  # Covers: dom~client-transaction~1
  # Needs: at
  Scenario Outline: A Transaction Writes Either Through a Schema's Transaction Log or Straight to Its Database
    Given a client transaction that <first>
    When the client transaction <second>
    Then the client transaction refused the last with SQLSTATE "0A000" and error code "E-SGC-174"
    And the client transaction refuses its next statements with SQLSTATE "25P02" and error code "E-SGC-109"

    Examples:
      | first                                  | second                                 |
      | holds a write for the log of "bank"    | writes straight to its database        |
      | wrote straight to its database         | holds a write for the log of "bank"    |

  @id:scn~domain-client-transaction_reads-how-a-statement-ends-its-transaction~1
  # Covers: dom~client-transaction~1
  # Needs: at
  Scenario Outline: A Statement Begins, Ends, or Changes Its Transaction Block, or Does Neither
    When the client transaction reads the control of "<statement>"
    Then the control is "<control>"

    Examples:
      | statement                       | control   |
      | BEGIN                           | BEGIN     |
      | start transaction read write    | BEGIN     |
      | COMMIT                          | COMMIT    |
      | end work                        | COMMIT    |
      | ROLLBACK                        | ROLLBACK  |
      | abort                           | ROLLBACK  |
      | SAVEPOINT before_fee            | SAVEPOINT |
      | ROLLBACK TO SAVEPOINT before_fee | SAVEPOINT |
      | RELEASE before_fee              | SAVEPOINT |
      | COMMIT PREPARED 'tx-1'          | NONE      |
      | INSERT INTO t VALUES (1)        | NONE      |
      | /* a */ /* b */ rollback work to before_fee | SAVEPOINT |
      | /* sgc: async */ COMMIT;        | COMMIT    |
      | start                           | NONE      |
      | ending                          | NONE      |
      | /* never closed COMMIT          | NONE      |

  @id:scn~domain-client-transaction_refuses-an-unknown-write-mode~1
  # Covers: dom~client-transaction~1
  # Needs: at
  Scenario: A Write Mode Setting That Is Neither async Nor sync Is Refused
    When the client session runs "SET sgc.write_mode = 'later'"
    Then the client transaction refuses it with SQLSTATE "22023" and error code "E-SGC-112"

  @id:scn~domain-client-transaction_keeps-only-the-session-setting-at-its-end~1
  # Covers: dom~client-transaction~1
  # Needs: at
  Scenario: Only the Session's Own Setting Stays When the Transaction Ends
    Given a client session that ran "SET sgc.write_mode = 'async'; SET LOCAL sgc.idempotency_key = 'pay-4712'"
    And a client transaction holding an asynchronous write into "transfers"
    When the client transaction ends
    Then the client transaction holds no writes and no idempotency key
    And the client transaction reads "INSERT INTO t VALUES (1)" as "ASYNCHRONOUS"
