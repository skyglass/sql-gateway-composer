# Keep Idempotency Keys for a Configured Time

**Milestone:** after OS-1

## Goal

Let an operator choose how long the gateway recognizes a resend: every instance remembers each idempotency key, each
instance-group entry key, and each transaction outcome for `sgc.gateway.idempotency.retention` (24 h by default), with
a count as a safety cap, instead of the last 100 000 of all logs together, so a client gets the plain promise "a resend
within the retention is answered as the first send" (maintainer, 2026-12-25: "confirm all").

## Design (proposed, to be confirmed with the maintainer)

* **The same value on every instance (ADR-52):** the retention and the cap are rows of the gateway's configuration
  tables, written through its own transaction log (ADR-77), so every instance applies a change at the same entry and
  forgets the same keys; a plain per-instance setting would let two instances answer the same resend differently.
* **By time, capped by count:** a key is forgotten once it is older than the retention by the instance group's time,
  or, when the cap is reached, the oldest first; reaching the cap logs a warning code with its mitigation.
* **What it covers:** the idempotency keys of client writes, the keys of the instance group's own entries, and the
  transaction outcomes the apply keeps for clients that wait for one.
* **Seen and sized:** a gauge of the oldest remembered key's age and of the count; the user guide states the memory per
  key (about 150 to 250 bytes on each instance and in each snapshot) and that the processed mark of a handler, not the
  key, deduplicates for good (`apply-every-event-once-per-handler`).
* **Snapshots:** the remembered keys keep their time, and a snapshot of the earlier format is read with the time of its
  restore.

## Scope

* The three remembered sets, their configuration rows, the gauges, and the user guide.

## Out of Scope

* A handler's processed marks, which deduplicate for good.

## Dependencies

* `compact-the-transaction-log-into-day-objects`

## Acceptance Criteria

* A resend within the retention is answered as the first send, and one after it is a new write; with two instances,
  both answer the same (ADR-52).
* A changed retention takes effect at the same log entry on every instance, and the cap logs its warning code.
* The gauges show the oldest key's age and the count, and the user guide documents the setting with its default and its
  memory per key.

## Trace Targets

* A new requirement of the write-intake context with its scenarios, `Status: proposed` until implemented.

## Tasks

- [ ] Write the requirement and its scenarios, `@pending`, and a proposed ADR for the time-based retention.
- [ ] Implement the retention by time with the cap, the configuration rows, and the gauges; red glue first.
- [ ] Prove two instances answering the same resend in an integration test, and document the setting.
