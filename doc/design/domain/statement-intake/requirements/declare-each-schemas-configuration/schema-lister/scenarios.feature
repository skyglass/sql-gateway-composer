Feature: schema-lister
  Every client logged in through the gateway must be able to list with SQL the replicable declarations and the buffered registrations of its session's reference that its role may use, with how the gateway treats each schema, and who declared it only when that is the client itself.

  Background:
    Given the DBA created role "teller" with a password, and schema "accounts" owned by "teller"

  @id:scn~statement-intake.schema-lister-lists-what-the-client-may-use~1
  # Covers: req~declare-each-schemas-configuration~2
  # Covers: uc~statement-intake.schema-lister~1
  # Needs: at
  Scenario: List the registrations and declarations the client may use, and name only the client as their declarer
    Given these schemas are registered:
      | schema    | mode       | reference   | declared by | teller's role         |
      | accounts  | REPLICABLE | rewind-bank | teller      | owns it               |
      | ledger    | BUFFERED   | rewind-bank | gateway     | has USAGE             |
      | vault     | BUFFERED   | rewind-bank | dba         | has no privilege      |
      | gone      | BUFFERED   | rewind-bank | teller      | the schema is dropped |
      | warehouse | REPLICABLE | reference   | teller      | owns it               |
    When the teller lists the declarations with "SHOW GATEWAY SCHEMAS"
    Then the result has the columns "schema", "mode", "reference", "declared_by", "declared_at", and "databases"
    And it lists exactly:
      | schema   | mode       | reference   | declared_by |
      | accounts | REPLICABLE | rewind-bank | teller      |
      | ledger   | BUFFERED   | rewind-bank |             |

  @id:scn~statement-intake.schema-lister-leaves-out-a-pass-through-row-of-an-older-release~1
  # Covers: req~declare-each-schemas-configuration~2
  # Covers: uc~statement-intake.schema-lister~1
  # Needs: at
  Scenario: Leave out a pass-through declaration an older release wrote during a rolling upgrade, and remove it at the next start
    Given an instance of the older release declared schema "accounts" as "PASS_THROUGH" on reference "rewind-bank" for "teller"
    When the teller lists the declarations with "SHOW GATEWAY SCHEMAS"
    Then it does not list schema "accounts"
    And the next transaction takes the route "PASS_THROUGH" to the default reference for schema "accounts", as if the row did not exist
    And the next start of the gateway removes the declaration of schema "accounts", with an audit row "PASS_THROUGH -> -" by "gateway start"
