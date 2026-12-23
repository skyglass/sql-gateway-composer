@domain
Feature: Replicated Write Pinner Domain Service
  Decides a write into an exclusive replicable virtual schema from its provider's rewrite: pinned, or refused by a rule.

  Background:
    Given a write into the exclusive schema "bank" from a session of login "teller" whose schema is "bank"

  @id:scn~domain-replicated-write-pinner-domain-service_refuses-a-write-the-provider-cannot-pin~1
  # Covers: dom~replicated-write-pinner-domain-service~1
  # Needs: at
  Scenario: A Write the Provider Cannot Pin Is Refused
    Given the provider cannot pin the write
    When the pinner decides the write
    Then the write is refused by rule "E-SGC-165" with SQLSTATE "0A000"

  @id:scn~domain-replicated-write-pinner-domain-service_refuses-a-value-by-the-providers-rule~1
  # Covers: dom~replicated-write-pinner-domain-service~1
  # Needs: at
  Scenario: A Value the Provider Cannot Keep the Same Is Refused by the Provider's Rule
    Given the provider refused the write by rule "E-PG-19" with SQLSTATE "0A000"
    When the pinner decides the write
    Then the write is refused by rule "E-PG-19" with SQLSTATE "0A000"

  @id:scn~domain-replicated-write-pinner-domain-service_refuses-a-read-outside-the-schema~1
  # Covers: dom~replicated-write-pinner-domain-service~1
  # Needs: at
  Scenario Outline: A Write That Reads a Relation Outside the Schema Is Refused
    Given the provider pinned the write of "bank.transfers", which names the relations "<relations>"
    When the pinner decides the write
    Then the write is <outcome>

    Examples:
      | relations                     | outcome                                           |
      | bank.transfers, public.people | refused by rule "E-SGC-164" with SQLSTATE "0A000" |
      | bank.transfers, accounts      | pinned                                            |

  @id:scn~domain-replicated-write-pinner-domain-service_pins-the-sessions-values-to-the-clients-own~1
  # Covers: dom~replicated-write-pinner-domain-service~1
  # Needs: at
  Scenario: A Value Read from the Session Takes the Client's Own, and the Write Keeps Its Route and Settings
    Given the provider pinned the write of "bank.transfers" with the slots "$1 now(), $2 current_user, $3 current_schema"
    When the pinner decides the write
    Then the pinned values are "$1 now(), $2 current_user = teller, $3 current_schema = bank", with the route and the session's settings

  @id:scn~domain-replicated-write-pinner-domain-service_lets-only-a-member-of-a-writer-role-write~1
  # Covers: dom~replicated-write-pinner-domain-service~1
  # Needs: at
  Scenario Outline: Only a Member, Without Its Privileges, of a Role That Holds the Write's Privileges May Write
    Given the provider pinned the write of "bank.transfers" with the slots "$1 now()"
    And the reference answers that the login <answer>
    When the pinner decides the write and who may write it
    Then the write is <outcome>

    Examples:
      | answer                    | outcome                                           |
      | may write it              | pinned                                            |
      | may not write it          | refused by rule "E-SGC-166" with SQLSTATE "42501" |
      | could not be asked about  | refused by rule "E-SGC-167" with SQLSTATE "08001" |

  @id:scn~domain-replicated-write-pinner-domain-service_draws-values-once-and-leaves-the-time-to-the-log~1
  # Covers: dom~replicated-write-pinner-domain-service~1
  # Needs: at
  Scenario: A Pinned Write's Drawn Values Are Drawn Once, and Its Acceptance Time Is Left to the Transaction Log
    Given the provider pinned the write of "bank.transfers" with the slots "$2 gen_random_uuid(), $3 random(), $4 now(), $5 current_user"
    And the write's own parameter "$1" is "10"
    When the pinner decides the write
    Then its parameters are "10", a UUID of version 4, a number from 0 to 1, no value, and "teller"
    And the gateway decides the slots "$2, $3, $4", which a resend of the same transaction may change
