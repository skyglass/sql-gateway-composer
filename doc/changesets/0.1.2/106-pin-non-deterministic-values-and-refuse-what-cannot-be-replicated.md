# GH-106 Pin Non-Deterministic Values and Refuse What Cannot Be Replicated

**Milestone:** OS-1

## Goal

Keep every write of an exclusive replicable virtual schema the same on the PostgreSQL reference and every subscriber:
the values that would differ per database are decided once and kept in the transaction log, and a statement that
cannot be kept the same is refused at intake with a reason that teaches, before anything is committed (R3, maintainer,
2026-12-09, after the reference project).

## Design (proposed, to be confirmed with the maintainer)

* **Pinned once, as slots (G1, maintainer, 2026-12-22, review of the GH-104 merge):** intake rewrites a write through the ANTLR token stream and
  replaces each value that would differ per database by a typed slot: `now()`, `current_timestamp`,
  `transaction_timestamp()`, and `statement_timestamp()` by one slot of the entry's acceptance time; `random()` and
  `gen_random_uuid()` by values drawn at intake; `nextval()` written in the statement by a slot of a value the log
  allocates; an omitted identity column moved to `033.1.10`, which reads defaults from the catalog (D3, maintainer, 2026-12-22, start of GH-106: "confirm all"). `commit-writes-to-the-transaction-log-and-apply-them-to-postgresql` fills the slots when it appends, so
  this issue delivers the rewrite, its preview, and the refusals, not yet the rows on the databases.
* **Refused as per-row or per-call values (G2, G3, maintainer, 2026-12-22, review of the GH-104 merge):** a per-row value in a set-based write
  (`INSERT ... SELECT gen_random_uuid() FROM ...`, `UPDATE ... SET x = random()`) and the per-call clocks
  `clock_timestamp()` and `timeofday()` are refused with their error codes and mitigations, as the reference project
  does.
* **Session settings in the entry (G3, maintainer, 2026-12-22, review of the GH-104 merge):** the entry carries the session's `TimeZone`,
  `DateStyle`, and `IntervalStyle`, and every database applies it with them, so a value converted to text is the same.
* **Session values and routes (after the reference project):** the values a statement reads from its session
  (`current_user`, `session_user`, `current_schema`, `search_path`, the time zone) are pinned to the session's declared
  values, `current_user` and `session_user` to the client's own login, never the apply login's (G4, maintainer, 2026-12-22, review of the GH-104 merge), and each statement's route by its schema's configuration is kept in the log with it, so a replay takes the
  same route.
* **Preview the rewrite (D1, maintainer, 2026-12-22, start of GH-106: "confirm all"):** a client sends a write with the leading marker
  `/* sgc: preview */` as a query and gets one row: `route`, `refusal` (empty when accepted), `rewritten_statement`
  (`$n` per slot), `pinned_values` (what each slot replaces, in order), and `session_settings`; nothing is run or
  logged. A preview is refused when the write itself would be (its login, its grants), so it shows nothing more.
* **The rewrite is the provider's (D2, maintainer, 2026-12-22, start of GH-106: "confirm all"):** an optional part of `StatementAnalyzer` answers the rewritten
  text, its slots in neutral kinds (acceptance time, drawn number, drawn UUID, sequence value, session value), and its
  refusals with `E-PG-` codes; the core never names a PostgreSQL function (ADR-214, `constr~database-neutral-core~1`).
* **Who may write (option B, maintainer, 2026-12-22, GH-106: "confirm all"):** a client writes an exclusive schema through the gateway as a member, without
  `SET` and `INHERIT`, of a role that holds the write's privilege on the table; the gateway reads the membership and
  the privilege through the catalog login and refuses any other write with `42501` and `E-SGC-166` (ADR-154).
* **The session's settings (maintainer, 2026-12-22, GH-106: "confirm all"):** the PostgreSQL relay reads `TimeZone`, `DateStyle`, and `IntervalStyle` with
  the session query it runs at login and after `SET`, and follows PostgreSQL's `ParameterStatus` messages; the
  WebSocket session reads them the same way; both hand them to intake as the SPI record `SessionSettings`.
  As built (maintainer, 2026-12-22, GH-106: "confirm all now"): the relay hands them to a statement's decision through
  `ClientStatements.decide(..., SessionSettings)` and to the preview through `ClientSessionAccess.settings()`; the
  WebSocket session reads them from its provider session (`ProviderSession.settings()`, which PostgreSQL answers from
  the parameters it reported to its driver, without a query); the pinned write holds its route and the settings.
* **Before the log, refusals now (D4, maintainer, 2026-12-22, start of GH-106: "confirm all"):** a write into an exclusive schema is rewritten and checked now; one
  that cannot be kept the same gets its own refusal, and one that can still gets the refusal that the log is not
  written yet, which `033.2` lifts.
* **Refused at intake:** a volatile function the gateway cannot pin, a write that reads a table outside the schema, a
  statement outside the grammar (`UNRECOGNIZED`), each with its error code and a mitigation; nothing is committed.
* The analysis runs on the grammar of `declare-each-schemas-configuration-and-route-statements-by-it` (ADR-178).
* **Security:** touches `impacts_external_interfaces_apis.md` (the preview marker answers only what the write itself
  would be allowed); no new threat.
* **A refusal records its rule and version (G5, maintainer, 2026-12-22, review of the GH-104 merge):** every refusal is written to the gateway's log
  with the rule that refused and the gateway's version, and counted by a metric tagged with the rule; nothing is stored
  in a table, because a refused statement commits nothing.

## Dependencies

* `declare-each-schemas-configuration-and-route-statements-by-it`
* `create-an-exclusive-replicable-virtual-schema`

## Demo Slice (Rewind Bank)

Dana previews a transfer written with `now()` and `gen_random_uuid()` and sees its rewritten text with one slot for
the acceptance time and the drawn identifier; a transfer with `clock_timestamp()` is refused with its reason. The same
timestamp and ID on the reference and the subscriber moved to
`commit-writes-to-the-transaction-log-and-apply-them-to-postgresql` (maintainer, 2026-12-22, review of the GH-104 merge).

## Acceptance Criteria

* A write with `now()`, `random()`, `gen_random_uuid()`, or `nextval()` is rewritten at intake
  with a typed slot per pinned value; the slots of one transaction's clock functions are one instant.
* A per-row value in a set-based write, `clock_timestamp()`, and `timeofday()` are refused with their error codes and
  mitigations; every refusal is logged with its rule and the gateway's version and counted by rule.
* A statement that cannot be kept the same is refused at intake with an error code and a mitigation, and nothing is
  committed to the log.
* The demo slice works at its test level.
* A statement that reads `current_user` or `current_schema`, or the time zone, is rewritten with the session's values
  (`current_user` the client's own login), and the pinned write holds its route and the session's `TimeZone`,
  `DateStyle`, and `IntervalStyle` for `033.2`'s log entry; a preview shows a write's rewritten text with its slots, and runs and logs nothing.

## Tasks

- [x] Specify the requirement and its scenarios (`@pending` first).
- [x] Rewrite the values into slots and refuse the rest at intake; preview the rewrite.
- [x] Document what is pinned and what is refused in the user guide (`write-an-exclusive-schema.md`).
- [x] Run the product discovery review before committing a visible change (PASS, in the commit).
- [x] Run `scripts/local-ci.sh --affected` (green, 6.3 min, 33 changed classes at 92.0%), and Sonar in the final pre-merge check (the pull request's six findings fixed; 13 older ones remain outside it); record the acceptance evidence.

## Trace Targets

* req~keep-replicated-writes-the-same-on-every-database~1, written at the start of this issue

## Planning Audit

Overall: PASS

Sources read: `AGENTS.md`, this changeset, `033.2-commit-writes-to-the-transaction-log-and-apply-them-to-postgresql`,
`033.1.10-detect-hidden-non-determinism`, ADR-154, ADR-178, the completed GH-104 changeset, and the reference
project's decision on non-deterministic statements and its preview of a rewrite (Socratic review of the GH-104 merge,
2026-12-20).

| Gate | Kind | Status | Why | Fix target |
|---|---|---|---|---|
| acceptance-criteria-traced | REQUIRED | PASS | each criterion maps to a planned scenario group | |
| trace-targets-exist | REQUIRED | PASS | `req~keep-replicated-writes-the-same-on-every-database~1` and ADR-214 written | |
| dependencies-done | REQUIRED | PASS | G1 applied: this issue rewrites into slots; filling them and the same rows on every database moved to `033.2` | |
| open-questions-resolved | REQUIRED | PASS | G2 to G5 decided (maintainer, 2026-12-22, review of the GH-104 merge); D1 to D4 decided at the start | |
| scope-stays-in-bounds | FLAG | PASS | defaults, triggers, and hidden functions stay in `033.1.10` | |
| failure-paths-tested | FLAG | PASS | G2 and G3: per-row values and per-call clocks are refused | |
| scales-without-architecture-change | FLAG | PASS | the rewrite runs on the intake's ANTLR analysis of ADR-178 on every instance | |
| events-stay-the-source-of-truth | FLAG | PASS | pinned values live in the log entry, never re-evaluated | |
| built-as-the-gateways-own-client | FLAG | PASS | G5: a refusal is logged and counted, nothing stored | |
| contract-derived-before-code | FLAG | PASS | pre: a write into an exclusive schema; post: a pinned write or a refusal with its rule, nothing run; invariant: one slot per acceptance time per transaction | |

## Acceptance Evidence

| Acceptance criterion | Evidence | Result |
|---|---|---|
| `now()`, `random()`, `gen_random_uuid()`, `nextval()` are rewritten into typed slots; one transaction's clocks share one instant | `scn~statement-intake.replicated-write-pinner-previews-the-pinned-values-of-a-write~1` and `...-gives-every-clock-of-a-transaction-one-instant~1` (`ReplicatedWritePinnerUseCaseAcceptanceTest`, `GatewayCucumberIT`, real PostgreSQL); `PostgresqlWritePinnerTest` | Verified |
| A per-row value in a set-based write, `clock_timestamp()`, and `timeofday()` are refused with codes and mitigations; each refusal is logged with its rule and the gateway's version and counted by rule | `scn~statement-intake.replicated-write-pinner-refuses-what-it-cannot-keep-the-same~1` (`E-PG-18`, `E-PG-19`, `E-PG-20`, `E-SGC-164`; the log line and `sgc.intake.refused{check=<rule>}`); `MicrometerPinRefusalsTest` | Verified |
| A statement that cannot be kept the same is refused at intake, and nothing is committed | the same scenario's "nothing was run on either database"; `scn~...-lets-a-pinnable-write-wait-for-the-log~1` (`E-SGC-20`, nothing run) | Verified |
| The demo slice works at its test level | the six scenarios run on `bank.transfers` of Rewind Bank's schema through the gateway, `scripts/local-ci.sh --affected` green (6.9 min) | Verified |
| `current_user`, `current_schema`, and the time zone take the session's values; the pinned write holds its route and `TimeZone`, `DateStyle`, `IntervalStyle`; a preview shows the rewrite and runs and logs nothing | `scn~...-pins-the-sessions-values-and-settings~1`; `dom~replicated-write-pinner-domain-service~1` scenario "takes the client's own, and the write keeps its route and settings"; `scn~...-refuses-a-preview-the-write-would-not-pass~1` (`E-SGC-166`); the send path and the WebSocket session: `NeutralSessionDecisionsTest`, `PostgresqlSessionSettingsTest`, `JdbcProviderSessionTest` | Verified |
