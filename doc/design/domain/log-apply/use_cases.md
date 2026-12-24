# Log Apply Use Cases

The use cases of the log apply bounded context ([model](model.md)), with their actors. Their scenarios are filed under the requirements they prove, listed in [feature.md](feature.md).

| Bounded context (module) | Activity | Use case | Actor |
|---|---|---|---|
| [Log Apply](model.md) (`log-apply`) | `log-apply` | `exactly-once-applier` | see its item |
| [Log Apply](model.md) (`log-apply`) | `log-apply` | `buffered-batch-applier` | see its item |
| [Log Apply](model.md) (`log-apply`) | `log-apply` | `deadline-keeper` | see its item |
| [Log Apply](model.md) (`log-apply`) | `log-apply` | `data-error-policy-applier` | see its item |
| [Log Apply](model.md) (`log-apply`) | `log-apply` | `partition-value-releaser` | see its item |
| [Log Apply](model.md) (`log-apply`) | `log-apply` | `refused-write-reporter` | see its item |
| [Log Apply](model.md) (`log-apply`) | `log-apply` | `target-resumer` | see its item |
| [Log Apply](model.md) (`log-apply`) | `log-apply` | `direct-change-recorder` | see its item |
| [Log Apply](model.md) (`log-apply`) | `log-apply` | `journal-only-write-guard` | see its item |
| [Log Apply](model.md) (`log-apply`) | `log-apply` | `periodic-log-applier` | see its item |
| [Log Apply](model.md) (`log-apply`) | `log-apply` | `baseline-retention-holder` | see its item |
| [Log Apply](model.md) (`log-apply`) | `log-apply` | `transaction-log-replayer` | see its item |

## Use Case Items

Every use case is an OpenFastTrace item (`uc~`): it covers its actors, and its scenarios cover it together with the requirement they prove; the process it runs comes with its backlog issue.

### exactly-once-applier

`uc~log-apply.exactly-once-applier~1`

Status: draft

Covers:
- `act~service-instance~1`

Needs: scn

### data-error-policy-applier

`uc~log-apply.data-error-policy-applier~1`

Status: proposed

Covers:
- `act~service-instance~1`

Needs: scn

### partition-value-releaser

`uc~log-apply.partition-value-releaser~1`

Status: proposed

Covers:
- `act~administrator~1`

Needs: scn

### refused-write-reporter

`uc~log-operations.refused-write-reporter~1`

Status: proposed

Covers:
- `act~service-instance~1`

Needs: scn

### buffered-batch-applier

`uc~log-apply.buffered-batch-applier~1`

Status: proposed

Covers:
- `act~service-instance~1`

Needs: scn

### deadline-keeper

`uc~log-apply.deadline-keeper~1`

Status: proposed

Covers:
- `act~service-instance~1`

Needs: scn

### dead-letter-retrier

`uc~log-apply.dead-letter-retrier~1`

Status: proposed

Covers:
- `act~administrator~1`

Needs: scn

### dead-letter-purger

`uc~log-apply.dead-letter-purger~1`

Status: proposed

Covers:
- `act~service-instance~1`

Needs: scn

### target-resumer

`uc~log-apply.target-resumer~1`

Status: proposed

Covers:
- `act~administrator~1`

Needs: scn

### direct-change-recorder

`uc~write-intake.direct-change-recorder~1`

Status: proposed

Covers:
- `act~service-instance~1`

Needs: scn

### journal-only-write-guard

`uc~write-intake.journal-only-write-guard~1`

Status: proposed

Covers:
- `act~service-instance~1`

Needs: scn

### periodic-log-applier

`uc~log-apply.periodic-log-applier~1`

Status: proposed

Covers:
- `act~service-instance~1`

Needs: scn

### baseline-retention-holder

`uc~transaction-log.baseline-retention-holder~1`

Status: proposed

Covers:
- `act~service-instance~1`

Needs: scn

### transaction-log-replayer

`uc~log-apply.transaction-log-replayer~1`

Status: proposed

Covers:
- `act~administrator~1`

Needs: scn

