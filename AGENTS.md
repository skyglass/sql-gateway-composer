# AGENTS.md

The project's workflows are skills in `.claude/skills/<name>/SKILL.md`. Start every session with
`scripts/workflow-state.py`, and read `PLAN.md` for the milestone and the next issue.

## Build order (maintainer, 2026-12-09)

The foundation comes first, and everything else builds on it; all three phases are OS-1, which ends with working demos:

1. a working prototype: Java, Python, and Go clients through the gateway, logging in with their own Keycloak token, with
   asynchronous SQL and asynchronous transactions;
2. replicable virtual schemas that replicate through a transaction log;
3. event sourcing on top, with Semantic Graph Composer as the client library: the gateway records the domain events of
   every save in its transaction log, replays them, and answers as of any time; the demos annotate their aggregates and
   events with Semantic Graph Composer (maintainer, 2026-12-17).

Always synchronize the backlog plan with the reference project's implemented issues before planning, and answer design
questions from its implementation before asking (`follow-the-reference-project`); never write its name or location
anywhere in the repository. The gateway keeps its configuration in plain SQL tables of a replicable schema, never on
aggregates of its client library, so the gateway does not depend on a library that depends on it (ADR-77).

## What the product is

SQL Gateway Composer turns any relational database into a distributed database: with only the gateway, S3-compatible
storage, and the database, and no message broker, the database gets an ordered, replicated log with the principles of a
distributed log (ADR-216). It is a scalable SQL gateway behind a load balancer, with high write throughput and replicable
databases, and it composes event-sourced persistence on any relational database on top with its client library,
[Semantic Graph Composer](https://github.com/skyglass/semantic-graph-composer):

* **A load-balanced gateway.** Traefik spreads the clients over several gateway instances on Jetty with HTTP/2, which
  agree on one order of their entries in one instance group; a local cache is never the only source of truth (ADR-52).
* **High write throughput.** An asynchronous write is answered once it is durable in the write log in object storage,
  and the buffered writes are applied to the database in batches, one commit per batch (ADR-149, ADR-150, ADR-180).

* **Composition, at build time, in Semantic Graph Composer.** Its annotations mark the aggregates, entities, value
  objects, and domain events; its build generates the SQL, the schema, and the Flyway migrations, which go through the
  gateway. `sgc-composer` and `sgc-model` stay until the demos run on it, and then retire
  (`adopt-semantic-graph-composer-in-the-demos-and-retire-sgc-composer`, ADR-72).
* **Strict event sourcing.** Every save is one SQL transaction. Its events are appended to an append-only, time-series
  event table, the only source of truth. The state is derived from the events, and every state can be rebuilt by
  replaying them, now or as of any time (`constr~event-sourcing-integrity~1`). Each schema has one record of its
  events: for a captured replicable schema the database's event table, which the gateway's log copies from the WAL;
  for an exclusive replicable virtual schema the gateway's transaction log, of which every database is a derived view
  (ADR-216).
* **A SQL gateway in front of the database.** It speaks the database's wire protocol and forwards each client's own
  login. It passes SQL through unchanged and replicates schemas to subscriber databases through its own transaction
  log, with a chained checksum per transaction: a captured replicable schema is read from the database's write-ahead log,
  and an exclusive replicable virtual schema is written only through the gateway (ADR-80, ADR-160).
* **Self-hosting.** The gateway keeps its own configuration in a replicable schema on its own transaction log, so it
  is replicated and replayable like a client's (ADR-77).
* **A JDBC driver of the gateway.** `sgc-jdbc`, the main supported client of OS-1, is a thin driver over the
  gateway's database-neutral protocol on WebSocket, with Keycloak login; an application that wants only the database's own behaviour keeps the database's own driver
  and points it at the gateway (ADR-152, ADR-153).
* **The database authorizes.** PostgreSQL checks each client's own login and its role's grants decide; Keycloak issues
  tokens and admits clients; the gateway acts for no one (ADR-58, ADR-61, ADR-145).
* **Database neutrality.** Every database interaction is a pluggable provider: PostgreSQL first, Apache Iceberg in
  OS-2 (maintainer, 2026-12-13). OS-1 has exclusive replicable virtual schemas with their own transaction log in object
  storage, in the proprietary format, starting empty or from an existing PostgreSQL schema (ADR-154, ADR-156); the
  Iceberg format of the log and a start from a customer's Iceberg installation follow in OS-2. Nothing outside a
  provider depends on a specific database (`constr~database-neutral-core~1`, ADR-56, ADR-151).

## Status reports

* While working, post a one-line status at least every 30 seconds, even when nothing changed. During a long run,
  include the time left and the expected end. Run long commands in the background and post status lines while
  waiting.

## Asking and acting (maintainer's standing rules)

* **Agents only with permission (maintainer, 2026-12-13):** never start a subagent or parallel agents on your own; ask the maintainer each time and start one only after an explicit yes. Do the work yourself otherwise.
* Ask before any decision of your own: renaming, restructuring, keeping or removing more than the request says.
  Apply explicit requests exactly as given. Ask only real decisions, briefly, in plain text.
* Chain commit, push, and merge with `&&`, never `;`: a failed commit stops the push and the merge.
* Never merge without an explicit "merge". Never open other issues, branches, or pull requests unless asked, except
  the next issue's right after a merge reached `origin/main` (`create-pr-for-backlog-issue`, step 3).
* Keep the first milestone as simple as works; governance complexity goes to later issues.
* Install a missing tool (user-level) instead of skipping a check.
* Never change CI workflow files unless asked for that exact change, and keep it minimal: edit the existing file,
  never rewrite it. Never start, rerun, cancel, enable, or disable a workflow.
* A push cancels a running build of the same branch: never push while one runs, and say before pushing that the push
  starts a build.
* No secrets in the repository or on a command line, no telemetry, no personal data in external requests
  (`constr~no-internal-telemetry~1`, ADR-49).
* Never name other projects in code, comments, commits, or documents. The one exception is Semantic Graph Composer
  (`https://github.com/skyglass/semantic-graph-composer`), this project's client library, which may be named in the
  README, documents, the demos, and commits (maintainer, 2026-12-17).

## Spec-Driven Development

* Treat these as the source of truth:
  * `doc/system_requirements.md` and `doc/design_index.md`, with the design chapters they reference;
  * the domain model of each bounded context (`doc/design/domain/<context>/`);
  * `doc/changesets/`.
* Before implementing an issue, update its changeset. Derive the code and test tasks from the requirements, the
  design, and the quality requirements.
* Before every commit of a change a person can see, run the `product-discovery` skill. Add a `Product review:` line
  to the commit message. A visible change is an API, a configuration, an error, a metric, a scenario, a generated
  repository, or the user guide.
* Implement every feature and bug fix through the reconciliation sequence of `implement-issue`, in this order:
  1. the acceptance scenarios, with the backlog issue;
  2. the domain model and the diagrams, with the scenarios (`reconcile-domain-model`, `reconcile-diagrams`);
  3. the Cucumber acceptance tests, with both: red first, and red only locally (`reconcile-acceptance-tests`);
  4. the code, with all three (`sync-domain-model`).
  
  `reconcile-code-implementation` and `reconcile-acceptance-implementation` run steps 3 and 4 in one go.
* Keep OpenFastTrace IDs stable unless their meaning changes. Put trace tags (`[impl -> <target>]`,
  `[utest -> <target>]`) next to the smallest relevant method or test.
* Start every workflow from `scripts/workflow-state.py` and end it with the workflow handoff of the developer guide
  (ADR-11). A changeset passes its planning audit before any code (ADR-12). It proves each acceptance criterion in
  `## Acceptance Evidence` before it is completed (ADR-13).
* **Requirements, threats, and decisions (trace rules):** every trace item traces upward and carries its evidence,
  ADR-166 (`TraceRulesArchitectureTest`, one test per rule):
  * A requirement (`req~`) covers its feature and needs `scn`, plus `dsn` or `thrt` when one covers it; it lives in its
    bounded context, in `doc/design/domain/requirements/global/` when product-wide, or in
    `doc/design/domain/requirements/security/` when a security requirement no context owns (ADR-9).
  * A constraint (`constr~`) is a root item: it covers nothing and needs `dsn`.
  * A threat (`thrt~`, in the nine documents of ADR-163) covers what it endangers and needs `dsn`.
  * A decision (`dsn~`) covers what it serves (a requirement, constraint, threat, or broader ADR) from the start. A
    draft or approved ADR needs `utest` or `itest`, and `impl` only where production code carries it, never as a
    placeholder (`enforce-architecture-rules`, "Evidence of an ADR"); a proposed ADR has no evidence needs.
  * A covered item lists the covering type in its `Needs`; ADR chains have no cycle; code and test tags never point
    at a `req~`. Behavior a client sees is always a requirement with scenarios, never only an ADR.
  * Every change keeps the security assessment current (`maintain-security-requirements`).
  * Every general decision gets an ADR in `doc/design/architecture_decisions.md` or a constraint in
    `doc/design/constraints.md`, with a stable ID. It starts `Status: proposed`. The issue that enforces it promotes
    it to `draft` with `Needs` and evidence: an ArchUnit test (`enforce-architecture-rules`) or a build check.
  * Backlog issues, reviews, and skills refer to the ID instead of restating the rule.
* Question every OS-2 design against the quality goals of OS-2 (backlog issue 042): can the current architecture
  reach each goal it touches, and if not, which improvement can (`question-the-architecture-against-the-quality-goals`).
* Name everything by ADR-23 with the `naming` skill.
* Build the product from Rewind Bank (`doc/demo/rewind-bank/`): every OS-1 issue makes its `## Demo Slice` work at
  its test level first. Prove each trace item at its level with Cucumber, OpenFastTrace, and event-sourcing test
  patterns (`doc/design/testing_strategy.md`, ADR-96 to ADR-100).
* No event may stay unprocessed, and every effect happens once (ADR-115 to ADR-118):
  * Every consumer group, the gateway's own included, has a retry policy and a dead-letter channel. Decisions on dead
    letters are repeatable and idempotent.
  * Every producer sends an idempotency key, and every handler declares its effect: database effects commit with
    their processed mark, and outside effects take an idempotency key.
  * Every new handler or producer has a test that redelivers and resends.
* Keep `doc/design/domain` and the Java code the same with `sync-domain-model`. Cucumber is the main proof, and
  `DomainModelSynchronizationArchitectureTest` compares documents and types (ADR-18). Use cases coordinate; the rules
  live in aggregates and domain services (ADR-19). Specify domain classes with rules by `dom` items
  (`specify-domain-classes`, ADR-41).
* Design every REST endpoint with `design-rest-endpoint` (ADR-25, ADR-26). Place every class in the hexagonal layers
  of its module with `design-domain-architecture` (ADR-20). A REST controller only delegates to one use case (ADR-21).
* Build every exception and warning message with the error codes of `sgc-errors`: `E-`/`W-`/`F-`, the module's prefix
  from `error_code_config.yml`, and mitigations (ADR-48).
* Everything works with several gateway instances; a local cache is never the only source of truth (ADR-52).
* Build the gateway from specification to deployment exactly the way a client application is built with it (ADR-77,
  ADR-95):
  * The gateway's configuration is plain SQL tables of a replicable schema, written through its own transaction log,
    which each instance applies to its own lifecycle (ADR-77).
  * Failures that wait for a person are dead letters, which are aggregates that can be retried by replay.
  * Every lifecycle can be travelled back in time and replayed.
  * Never add an in-memory registry for state that the configuration tables can hold (ADR-52).

## Checks and tests

* Check a change by its scope: `scripts/local-ci.sh --affected`. It runs:
  * the tests of the modules and bounded contexts the change touched, without `Slow` tests;
  * the architecture, layout, and catalog tests, and a smoke set;
  * the trace, Grype, and the 90% coverage gate of the changed classes.
  
  A documentation-only change runs only the trace and the document checks. While implementing, run only the new or
  changed tests.
* **Time budget:** the scoped check takes about 7 minutes. At 10 minutes or more, first warn the maintainer with the
  measured time, the slowest steps and tests (from the logs and the Surefire and Failsafe reports), and suggested
  actions. Shorten test runs only after the maintainer confirms. Which checks to run in each situation is the table
  "Which checks to run when" of the developer guide.
* After a failed check step, collect every finding of the same build, fix them all in one round, then run a targeted
  recheck, never the whole check again.
* Tag a test `Slow` when its own run takes more than about 5 s or it starts a container of its own; it runs in the
  daily build only. A pull-request check stays under 10 minutes.
* GitHub Actions runs the full build once a day on `main` (`Daily CI`, ADR-34): `ci-build.yml` stays disabled between
  runs, `daily-ci.yml` enables and starts it, and `daily-ci-result.yml` disables it again. A pull request, a push, or a
  merge starts no build. Look at the latest `Daily CI result` run each day and fix what it reports first.
* Integration tests share one PostgreSQL container per build across test JVMs (`SharedTestDatabase`, ADR-35):
  `source scripts/testcontainers-env.sh`, and clean up afterwards with `manage-test-docker`.
* Before a partial commit, check `git diff --cached`: `git rm` stages its deletions at once.
* When a database, its driver, or its image behaves differently from its documentation or from what a design assumed,
  record it in `doc/design/postgresql_database_issues.md` (`document-database-issue`).

## Backlog and changesets

* Planned issues live in `doc/backlog/<NNN>-<slug>.md`, numbered in implementation order. The lowest number is next,
  and numbers never change. After implementation, an issue moves to `doc/changesets/<version>/` under its GitHub
  number and gets a line in `doc/changes/changes_<version>.md` (`manage-issues`, "complete").
* A global process in `doc/design/processes/` references the domain processes of each context (ADR-33). Every global
  process has one scenario in `doc/end_to_end_testing_scenarios.md`, and every scenario has a test, tagged `pending`
  until it is implemented (`maintain-end-to-end-scenarios`, ADR-31).
* Keep modules cohesive and loosely coupled, without duplicated code (ADR-2, `maintain-multi-module-project`).
* Run the local SonarQube analysis (`scripts/sonar-local.sh --skip-build`, `sonar-local`) only in the final pre-merge
  check, once every other check is green, never in the first scoped check or a recheck (maintainer, 2026-12-10), and fix
  every issue and hotspot of the pull request's code.
* As the last step of every pre-merge check, after every check has passed and before the pull request is reported
  ready, run the user-level skill `cross-project-pr-handoff`: read the sibling projects' pending PR handoffs, whose
  only results are confirmed backlog changes on this pull request, mark them checked, and write this pull request's
  handoff.
* After a pull request is merged, delete its branch with `clean-merged-branch`. Releases follow the `release` skill,
  only when the user asks.
