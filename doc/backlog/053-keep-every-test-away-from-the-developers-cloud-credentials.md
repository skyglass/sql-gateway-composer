# Keep Every Test Away from the Developer's Cloud Credentials

**Milestone:** OS-1

## Goal

No test may load or use a developer's own cloud credentials. Today the test JVMs only point the object-storage SDK's
configuration and credential files at empty files (ADR-155); the credential environment variables still reach them,
the SDK may still ask the instance metadata service, and nothing checks these settings. A test gateway started in a
process of its own inherits the whole environment (cross-project PR handoff at the merge review of GH-108, maintainer, 2026-12-23: "confirm all").

## Design (proposed, to be confirmed with the maintainer)

* Surefire and Failsafe exclude the cloud credential environment variables (`excludedEnvironmentVariables`) and turn
  the instance metadata service off; the configuration and credential files stay pointed at empty files.
* A test process that starts a gateway of its own starts it from an empty environment and adds only what the test
  needs.
* Object-storage tests keep passing their synthetic keys explicitly.
* A unit test reads only the build files and the fixture's environment, never the machine's.

## Dependencies

* none

## Acceptance Criteria

* A unit test fails when Surefire or Failsafe no longer excludes the credential variables, no longer turns the instance
  metadata off, or no longer points the configuration and credential files at empty files.
* A unit test of the fixture that starts a gateway process shows that its environment holds only what the fixture adds.
* Every object-storage test still passes with its synthetic keys.

## Tasks

- [ ] Exclude the credential variables and turn the instance metadata off for Surefire and Failsafe.
- [ ] Start the gateway processes of the tests from an empty environment.
- [ ] Write the unit tests of the build settings and the fixture's environment.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* `dsn~object-storage-behind-one-port~1` (ADR-155)

## Planning Audit

Overall: PENDING

Sources read: none yet; the first workflow step of this issue completes the audit.

| Gate | Kind | Status | Why | Fix target |
|---|---|---|---|---|
| acceptance-criteria-traced | REQUIRED | PENDING | | |
| trace-targets-exist | REQUIRED | PENDING | | |
| dependencies-done | REQUIRED | PENDING | | |
| open-questions-resolved | REQUIRED | PENDING | | |
| scope-stays-in-bounds | FLAG | PENDING | | |
| failure-paths-tested | FLAG | PENDING | | |
| scales-without-architecture-change | FLAG | PENDING | | |
| events-stay-the-source-of-truth | FLAG | PENDING | | |
| built-as-the-gateways-own-client | FLAG | PENDING | | |
