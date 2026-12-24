# Publish a Retry Class for Every Error Code

**Milestone:** OS-1

## Goal

A client library cannot tell from an error code whether it may resend the same transaction, must look up its outcome,
must correct its input, or needs its deployment fixed, so it reloads and re-applies where a plain resend would do. Every
error code of the gateway gets one retry class, published with the code (cross-project PR handoff at the merge review of GH-108, maintainer, 2026-12-23: "confirm all").

## Design (proposed, to be confirmed with the maintainer)

* Four classes: `retry` (resend unchanged, under the same idempotency key when it has one), `look-up` (the outcome is
  unknown: find it again before anything else), `fix-input`, and `fix-deployment`.
* The class lives with the code in `error_code_config.yml` and is shown in the user guide's error table; where it is
  carried in an answer (a field of the answer or of the problem detail) is decided with the maintainer.
* A dropped connection or a cancelled commit is `look-up`, never `retry`, unless the write carried an idempotency
  key; the user guide says so.

## Dependencies

* none

## Acceptance Criteria

* Every `E-SGC` and `W-SGC` code has exactly one retry class; a unit test fails for a code without one.
* The user guide lists each code's class and explains the four classes, with an unknown outcome as `look-up`.
* A scenario shows a client resending a `retry` refusal under the same key once, and looking up the outcome after a
  dropped connection.
* A password login whose password is an access token is refused with `E-SGC-75` and a mitigation that names the
  driver's `accessToken` property (cross-project PR handoff at the merge review of GH-111, maintainer, 2026-12-24:
  "confirm all").

## Tasks

- [ ] Add the retry class to every error code and its unit test.
- [ ] Publish the classes in the user guide.
- [ ] Write the scenarios of a resend and a look-up.
- [ ] Run `scripts/local-ci.sh --affected`, and Sonar in the final pre-merge check; record the acceptance evidence.

## Trace Targets

* `dsn~error-codes-with-mitigations~1` (ADR-48)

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
