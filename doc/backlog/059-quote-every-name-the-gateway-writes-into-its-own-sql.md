# Quote Every Name the Gateway Writes into Its Own SQL

**Milestone:** OS-1

## Goal

Every identifier and literal the gateway writes into the SQL it builds itself (the apply and its dead letters, the
configuration tables, the provisioning and grant statements, the readiness checks, the pinner's rewrite) goes through
one quoting function of its database provider, every value is bound, and a configured role, login, or schema name is
checked at start, so a name with a quote or mixed case can neither break a statement nor change its meaning
(cross-project handoff, maintainer, 2026-12-24: "confirm all").

## Design (proposed, to be confirmed with the maintainer)

* **One quoting function per provider:** an identifier in double quotes with each double quote doubled, a literal in
  single quotes with each single quote doubled, in the provider's dialect; a value is a bound parameter wherever the
  statement allows one.
* **A source check:** an architecture test reads the production sources (comments removed, literals blanked) and fails
  on a statement literal joined with a variable, a `formatted(...)`, `String.format(...)`, or an `append(...)` chain
  outside a few reviewed builders; each form has an example in the check's own test.
* **Configured names checked at start:** a configured role or login name that is not a plain lowercase name stops the
  gateway at start with an error code naming the setting, and is quoted anyway as a second defence.
* **Names read as the database reads them:** a plain configured schema name is folded to the database's case, a quoted
  one keeps its case, in every store and migration alike.
* **Security:** the injection threat of a configured or declared name is recorded with this decision
  (`maintain-security-requirements`).

## Scope

* The statements the gateway and its PostgreSQL provider build, the source check, and the start check of configured
  names.

## Out of Scope

* The SQL a client sends, which the gateway passes through unchanged.

## Dependencies

* GH-113 (`keep-a-dead-letter-log-of-the-transaction-logs-apply`)

## Acceptance Criteria

* An integration test with a schema, a table, and a column whose names contain double quotes and mixed case declares,
  writes, applies, and dead-letters through the gateway with every statement intact.
* The source check fails the build on a statement joined from a variable outside the reviewed builders, with an example
  of each form in its own test.
* A configured role or login name with an injection, upper case, a quote, a leading digit, or no characters stops the
  start with an error code naming the setting, without taking a connection.
* Each store and migration reads a configured schema name in three spellings the same way.

## Trace Targets

* a proposed ADR of the quoting rule, promoted to `draft` with the source check as its evidence

## Tasks

- [ ] Write the proposed ADR and the threat it mitigates.
- [ ] Route every built statement through the provider's quoting function and bind its values.
- [ ] Add the source check and the start check of configured names.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Demo Slice (Rewind Bank)

Rewind Bank's DBA declares a schema whose name needs quoting, and the teller's writes reach every database unchanged.
