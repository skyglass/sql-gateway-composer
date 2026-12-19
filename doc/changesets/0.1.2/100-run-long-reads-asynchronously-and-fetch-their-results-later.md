# GH-100 Run Long Reads Asynchronously and Fetch Their Results Later

**Milestone:** OS-1

## Goal

Let a client submit a long read, get a query ID at once, and fetch the result later, from any gateway instance, without
holding a connection or a thread while the database works (maintainer, 2026-12-07).

## Design (proposed, to be confirmed with the maintainer)

* **Plain SQL, no new driver:** `SELECT sgc.submit_query('<sql>', '<key>')` answers with the query's ID, and a resent
  submission with the same idempotency key gets the same ID (`AGENTS.md`: every producer sends one);
  `SELECT * FROM sgc.query_status('<id>')` with its state, start, end, row count, and error;
  `SELECT * FROM sgc.query_result('<id>')` with the rows, also in pages with `LIMIT` and `OFFSET`;
  `SELECT sgc.cancel_query('<id>')` cancels it. The gateway answers these itself; every other statement passes through.
  A read is submitted only by `sgc.submit_query`: `/* sgc: async */` keeps its one meaning for writes (maintainer,
  2026-12-18: "confirm all").
* **With the client's own login:** the gateway acts for no one (ADR-58, ADR-145): the read runs on a second database
  session of the client's own login, opened at submission and kept for the read until it ends, so it sees only what
  the client may see; the client's own connection stays free and may close. The gateway can open it from a token login
  on either protocol and from a password login through `sgc-jdbc`; a password login that PostgreSQL's protocol relays
  (SCRAM) leaves the gateway no password, so its submission is refused with a mitigation to log in with a token or
  through `sgc-jdbc`, and a token that expires before `statement-timeout` would end the read is refused too
  (maintainer, 2026-12-18: "confirm all"; 2026-12-19: "confirm a").
* **A changed role:** a session that ran `SET ROLE` or `SET SESSION AUTHORIZATION` cannot submit a long read: the
  asynchronous read is refused with `0A000` and a mitigation, as an asynchronous write is (`E-SGC-124`), because the
  read would run after the client left, outside the session that changed its role. A synchronous statement after the
  change passes through, and the database decides with its own grants; the gateway decides nothing for it (maintainer,
  2026-12-18).
* **Results in the database, not in the gateway:** the result goes into an unlogged table of the schema `sgc_results`
  owned by the client's login, so the database's own grants protect it and nothing is held in an instance's memory
  (ADR-52). It stays until `sgc.gateway.async-queries.result-ttl` (1 h) passes or the read is cancelled, also after a
  complete fetch, so a client that lost a page's answer fetches it again (maintainer, 2026-12-19: "confirm all").
  The DBA makes `sgc_results` owned by the gateway's apply login and grants the clients `USAGE` and `CREATE` on it: as
  the schema's owner the apply login drops expired and left-over results, and reads none of them (maintainer,
  2026-12-19: "confirm a").
* **The lifecycle in plain tables:** the query's states (submitted, running, completed, failed, cancelled, expired)
  are rows of a plain SQL table of the gateway's configuration schema, written through its own transaction log, never
  an aggregate of its client library (ADR-77), so every instance reports and fetches it, and an instance that crashes
  while a query runs leaves it `failed` with a mitigation after its lease ends, never `running` forever.
* **Limits:** `sgc.gateway.async-queries.max-running-per-client` (4), `sgc.gateway.async-queries.max-result-size`
  (1 GB), and `sgc.gateway.async-queries.statement-timeout` (1 h); a submission over a limit is refused with an error
  code and a mitigation (ADR-48). Only reads are accepted; writes use the asynchronous writes of
  `buffer-asynchronous-writes-of-a-schema-in-the-gateway`.
* **Signals:** queries by state, run time, result size, and expired results, to the customer's own monitoring.
* **Decision:** ADR-144 (`dsn~asynchronous-queries-with-expiring-results~1`, `proposed`).
* **Phase 1 of the build order** (maintainer, 2026-12-09): no dependency on `keep-every-instance-stateless`, which come with event sourcing in phase 3; one instance; a result is kept in the configuration database or object storage, never only in memory (ADR-52), so a later stateless scale-out changes no architecture.

## Contract (derived before code)

* **Submit.** Pre: a session sends `SELECT sgc.submit_query('<sql>', '<key>')` with a login the gateway can keep
  (`dom~long-read~1`). Post: one row of `sgc.sgc_long_read` in the configuration database is `submitted` (a resend
  under its key answers the same row), and the answer is its query ID. The login's token or `sgc-jdbc` password stays
  only in the memory of the instance that took the submission, never in a table, so that instance runs the read and
  holds its lease.
* **Run.** The instance opens a second session of the login, sets the database's own `statement_timeout`, and runs
  `CREATE UNLOGGED TABLE sgc_results.q_<id> AS SELECT row_number() OVER () AS sgc_row, r.* FROM (<sql>) r`, so the
  result is owned by the login and keeps the read's order; it checks the result's size, marks the row `completed` with
  its row count (or `failed`), and closes the session.
* **Follow and fetch.** `sgc.query_status` reads the row on any instance; `sgc.query_result` reads the result table on
  the client's own session, ordered by `sgc_row`, so the database's grants decide; another login is refused before
  either (`E-SGC-147`). A fetch drops nothing: a page can be fetched again until the result expires.
* **Cancel.** `sgc.cancel_query` marks the row `cancelled`; the instance that runs it cancels the database statement at
  its next lease renewal (every second) and drops what was created.
* **Expire.** The leader marks completed reads past their time to live `expired`, and drops their result tables, and
  those of failed or cancelled reads, with the reference's apply login, the owner of `sgc_results`.
* **Invariants.** A read is in exactly one state; an end state never changes; only its login sees it; a running read
  has one lease holder whose lease is renewed while it runs.
* **Interruption.** The instance stops before the run starts or while it runs: its lease ends, and any instance marks
  the read `failed` (`E-SGC-144`); a result table it left is dropped with the expired ones. The answer to a submission
  is lost: the client resends with the same key and gets the same query ID. The session's statement fails: the row is
  `failed` with the database's SQLSTATE.

## Dependencies

* `pass-postgresql-statements-through-with-the-clients-own-login`
* `authorize-clients-with-keycloak-roles-and-postgresql-grants`

## Demo Slice (Rewind Bank)

Ben submits the year-end balance report, closes his SQL tool, and fetches the result an hour later through another
gateway instance; `statement-worker` cannot fetch Ben's result.

## Acceptance Criteria

* The scenarios of `req~run-long-reads-asynchronously~1` pass at their levels: submit, status, paged fetch, cancel,
  expiry, a crash of the running instance, a fetch through another instance, a fetch by another client refused, and
  each limit refused with a mitigation.
* A submitted read runs with the client's own login and sees only what that login may read.
* A session that changed its role is refused when it submits a long read, with a mitigation; its synchronous statements
  pass through, and the database decides them.
* A long read runs on a second session of the client's own login, from a token or an `sgc-jdbc` password; a relayed
  password login and a token that expires before the statement timeout are refused with a mitigation.
* The four functions work through `sgc-jdbc` as through PostgreSQL's protocol: the WebSocket protocol answers rows the
  gateway gives itself, and `E-SGC-140` is gone.
* ADR-144 is `draft` with `Needs` and a test traced to it.
* The demo slice's documents or generated artifacts exist and are traced.

## Tasks

- [x] Specify the requirement and its scenarios (`@pending` first): `req~run-long-reads-asynchronously~1` with 13
      scenarios of the use case `long-read-runner` in statement intake.
- [x] Prove the long read's 12 rules red, then green (`LongReadDomainAcceptanceTest`, `LongReadTest`; `E-SGC-141` to
      `E-SGC-148`).
- [x] Specify the long read in the domain model: `dom~long-read~1` with 12 rules, the building block, the entity
      diagram, and the planned Code Mapping.
- [x] Write the query table, the four functions, the result tables, and their expiry.
- [x] Answer the gateway's own rows over the WebSocket protocol, so `sgc-jdbc` runs the four functions and
      `SHOW GATEWAY OUTCOME`.
- [x] Add the settings, the error codes, and the metrics; document them in the user guide with an example
      (`run-long-reads.md`; `sgc.gateway.long-read.ended`, `.run-time`, `.result-size`, `.expired`).
- [x] Write the tests, including a crash while a query runs and a redelivered submission
      (`LongReadRunnerUseCaseAcceptanceTest`: 17 scenarios on the shared PostgreSQL, the sgc-jdbc example included; the
      two token examples stay `@pending` until the database's OpenID validator runs in the scoped check).
- [x] Run the product discovery review before committing a visible change (PASS: Ben submits the year-end report,
      closes his tool, and fetches it through another instance; signal: `sgc.gateway.long-read.ended` by state).
- [x] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence
      (scoped check: only `LeaderElectionIT` failed, under load, and passed alone; the recheck is green with 90.3%
      coverage of 29 changed classes and no Grype finding; the evidence is recorded; Sonar: no open issue in this pull request's code after one round of 17 fixes).

## Acceptance Evidence

| Acceptance criterion | Evidence | Status |
|---|---|---|
| The scenarios of `req~run-long-reads-asynchronously~1` pass at their levels | `long-read-runner/scenarios.feature` in `GatewayCucumberIT` on the shared PostgreSQL, 17 of 17 (`LongReadRunnerUseCaseAcceptanceTest`, one `[at -> scn~...]` per scenario): submit, status, paged fetch, cancel, expiry, a stopped instance, another instance, another login, each limit; `long_read.feature` in `DomainClassCucumberTest` | Verified |
| A submitted read runs with the client's own login and sees only what that login may read | `scn~statement-intake.long-read-runner-runs-the-read-with-the-clients-own-login~1`: the database refuses the vault with `42501` | Verified |
| A role change refuses the submission; synchronous statements stay the database's | `scn~statement-intake.long-read-runner-refuses-a-long-read-after-a-role-change~1`: `E-SGC-142` with `RESET ROLE`, and the synchronous read refused by PostgreSQL as `reporting` | Verified |
| A second session from a token or an `sgc-jdbc` password; a relayed password and a short-lived token refused | `scn~statement-intake.long-read-runner-refuses-a-login-it-cannot-keep~1` (`E-SGC-149`, `E-SGC-150`); the `sgc-jdbc` password example of `scn~statement-intake.long-read-runner-serves-both-protocols~1`; a kept token in `LongReadRunnerUseCaseTest` and the domain rule admits-a-token-that-outlives-the-timeout; the two token examples end to end stay `@pending` (maintainer, 2026-12-19) | Verified |
| The four functions work through `sgc-jdbc`; `E-SGC-140` is gone | the `sgc-jdbc` example through the real WebSocket driver; `NeutralSessionDecisionsTest`; `ErrorCatalogTest` | Verified |
| ADR-144 is `draft` with `Needs` and a test traced to it | `Needs: impl, utest`; `LongReadRunnerUseCaseTest`, `JdbcLongReadsTest`, `PostgresqlResultTablesTest`, `ProviderLongReadDatabasesTest`; the trace has no defects | Verified |
| The demo slice's documents exist and are traced | `req~rewind-bank.fetch-the-year-end-report-later~1` with `scn~rewind-bank.fetches-the-year-end-report-through-another-instance~1` (`@pending` until the demo has Ben's report); the trace | Verified |

## Trace Targets

* req~run-long-reads-asynchronously~1
* dsn~asynchronous-queries-with-expiring-results~1

## Planning Audit

Overall: PASS

Sources read: `AGENTS.md`, this changeset, `doc/changesets/0.1.2/098-write-synchronously-and-asynchronously-with-three-clients.md`,
`doc/user-guide/README.md` ("The gateway's own protocol over WebSocket"), `doc/api/websocket-protocol-v1.md`
(merge review of GH-98, 2026-12-18).

| Gate | Kind | Status | Why | Fix target |
|---|---|---|---|---|
| acceptance-criteria-traced | REQUIRED | PASS | every criterion names its requirement, ADR, or demo slice | |
| trace-targets-exist | REQUIRED | PASS | `req~run-long-reads-asynchronously~1` and ADR-144 exist | |
| dependencies-done | REQUIRED | PASS | both dependencies are completed changesets | |
| open-questions-resolved | REQUIRED | PASS | N1 resolved: the read runs on a session of the client's own login kept for it (maintainer, 2026-12-18: "confirm all"); a session with a changed role is refused for a long read, and the database decides its synchronous statements (maintainer, 2026-12-18); was: N1: the read runs "as the client's role" by `SET ROLE`, but the gateway acts for no one and forwards the client's own login (ADR-58, ADR-145), and a read that runs after the client left holds no login of the client's; how it runs is undecided | design: run the read on a session of the client's own login kept for it, or refuse submission without one; maintainer decides |
| scope-stays-in-bounds | FLAG | PASS | N2 resolved by the `sgc-jdbc` criterion; was: N2: the gateway answers `sgc.query_status` and `sgc.query_result` with rows itself, which the WebSocket protocol cannot carry yet (`E-SGC-140`, GH-98), so `sgc-jdbc`, OS-1's main client, could not fetch a result | add a criterion: the four functions work through `sgc-jdbc`, which needs rows answered by the gateway over WebSocket |
| failure-paths-tested | FLAG | PASS | crash, cancel, expiry, refusals, and a redelivered submission are criteria or tasks | |
| scales-without-architecture-change | FLAG | PASS | results and lifecycle outside an instance's memory (ADR-52) | |
| events-stay-the-source-of-truth | FLAG | PASS | the lifecycle is recorded, not held in memory | |
| built-as-the-gateways-own-client | FLAG | PASS | N3 resolved: plain tables; was: N3: an `AsynchronousQuery` aggregate "generated by the composer" contradicts ADR-77 as restated in `AGENTS.md`: the gateway keeps its state in plain SQL tables of a replicable schema, never on aggregates of its client library | design: keep the query's lifecycle in plain tables of the gateway's configuration schema |

N4 (product, resolved: only `sgc.submit_query` submits a read): the marker `/* sgc: async */` already means "answer once durable" for writes (GH-98); on a read it would
mean "submit", one word for two behaviours. Suggested: keep only `sgc.submit_query`, or name the read's marker apart.
