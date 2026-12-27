# Check in the Build That Every Name Joined into SQL Is Quoted

**Milestone:** OS-1

## Goal

No schema, table, role, or login name reaches a statement the gateway writes unquoted, and a configured name that is
not a plain name stops the gateway at start, so a configuration value can never change the meaning of a statement
(maintainer, 2026-12-27: "confirm all").

## Design (proposed, to be confirmed with the maintainer)

* **One quoting function per provider:** every name the gateway joins into SQL (the apply tables `apply_position`,
  `apply_batch`, and `dead_letter`, the grant catalog reads, the replay and the dead-letter commands) is quoted by
  the database provider's dialect, and every value is bound as a parameter.
* **A source check in the build:** an architecture test reads the production sources with comments removed and
  literals blanked, and reports every operand joined into a statement literal, by `+`, `String.format`,
  `.formatted(...)`, or an `.append(...)` chain, unless the quoting function wrote it; a few reviewed builders are
  listed by name. Each form has an example in the check's own test.
* **Names checked at start:** the configured apply login, catalog login, and every other role or schema name of the
  gateway's settings must be a plain lowercase name; another value stops the start with an error code naming the
  setting and its mitigation, and the name is quoted anyway.

## Scope

* The SQL the gateway and its database providers write, and the settings that name roles and schemas.

## Out of Scope

* The clients' own SQL, which passes through unchanged.

## Dependencies

* `compact-the-transaction-log-into-day-objects`

## Acceptance Criteria

* The architecture test fails on an unquoted name joined by `+`, `String.format`, `.formatted(...)`, and
  `.append(...)`, and passes on the gateway's sources.
* A parameterized test refuses at start an apply login with an injection (`x; DROP SCHEMA bank CASCADE`), upper case,
  a quote, a leading digit, and an empty name, with an error code naming the setting, and takes no connection.
* A schema whose name needs quoting is applied and replayed like any other.

## Trace Targets

* A proposed ADR for the quoting of names, promoted with its architecture test, and `thrt~` of SQL injection through a
  configured name (`maintain-security-requirements`).

## Tasks

- [ ] Write the ADR and the threat, and the architecture test, red first.
- [ ] Quote every name through the provider's dialect, and check the configured names at start.
- [ ] Prove a schema whose name needs quoting.
