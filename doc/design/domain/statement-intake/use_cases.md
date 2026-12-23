# Statement Intake Use Cases

The use cases of the statement intake bounded context ([model](model.md)), with their actors. Their Gherkin scenarios are filed under the requirements they prove, listed in the [feature](feature.md); how they connect to the other contexts is in the global [Use Cases](../use_cases.md).

| Bounded context (module) | Activity | Use case | Actor |
|---|---|---|---|
| [Statement Intake](model.md) (`intake`) | `intake` | `statement-forwarder` | Client application, Analyst |
| [Statement Intake](model.md) (`intake`) | `intake` | `message-translator` | Client application |
| [Statement Intake](model.md) (`intake`) | `intake` | `domain-schema-publisher` | Developer, Administrator |
| [Statement Intake](model.md) (`intake`) | `intake` | `jdbc-driver` | Client application, Analyst |
| [Statement Intake](model.md) (`intake`) | `intake` | `connection-pooler` | Client application, Service instance |
| [Statement Intake](model.md) (`intake`) | `intake` | `statement-router` | Client application, Analyst |
| [Statement Intake](model.md) (`intake`) | `intake` | `statement-route-resolver` | Client application, Analyst |
| [Statement Intake](model.md) (`intake`) | `intake` | `client-session-opener` | Client application |
| [Statement Intake](model.md) (`intake`) | `intake` | `protocol-session-keeper` | Client application, Service instance |
| [Statement Intake](model.md) (`intake`) | `intake` | `neutral-protocol-session-server` | Client application |
| [Statement Intake](model.md) (`intake`) | `intake` | `database-provider-finder` | Administrator, Service instance |
| [Statement Intake](model.md) (`intake`) | `intake` | `schema-declarer` | DBA |
| [Statement Intake](model.md) (`intake`) | `intake` | `exclusive-schema-declarer` | DBA |
| [Statement Intake](model.md) (`intake`) | `intake` | `replicated-write-pinner` | Client application |
| [Statement Intake](model.md) (`intake`) | `intake` | `schema-lister` | DBA, Client application |
| [Statement Intake](model.md) (`intake`) | `intake` | `long-read-runner` | Client application, Analyst |

## Use Case Items

Every use case is an OpenFastTrace item (`uc~`, ADR-10): it covers the process that runs it and its actors, and its scenarios cover it together with the requirement they prove.

### statement-forwarder

`uc~statement-intake.statement-forwarder~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~client-application~1`
- `act~analyst~1`

Needs: scn

### message-translator

`uc~statement-intake.message-translator~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~client-application~1`

Needs: scn

### domain-schema-publisher

`uc~statement-intake.domain-schema-publisher~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~developer~1`
- `act~administrator~1`

Needs: scn

### jdbc-driver

`uc~statement-intake.jdbc-driver~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~client-application~1`
- `act~analyst~1`

Needs: scn

### connection-pooler

`uc~statement-intake.connection-pooler~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~client-application~1`
- `act~service-instance~1`

Needs: scn

### statement-router

`uc~statement-intake.statement-router~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~client-application~1`
- `act~analyst~1`

Needs: scn

### client-session-opener

`uc~statement-intake.client-session-opener~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~client-application~1`

Needs: scn

### protocol-session-keeper

`uc~statement-intake.protocol-session-keeper~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~client-application~1`
- `act~service-instance~1`

Needs: scn

### neutral-protocol-session-server

`uc~statement-intake.neutral-protocol-session-server~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~client-application~1`

Needs: scn

### database-provider-finder

`uc~statement-intake.database-provider-finder~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~administrator~1`
- `act~service-instance~1`

Needs: scn

### statement-route-resolver

`uc~statement-intake.statement-route-resolver~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~client-application~1`
- `act~analyst~1`

Needs: scn

### schema-declarer

`uc~statement-intake.schema-declarer~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~dba~1`

Needs: scn

### exclusive-schema-declarer

`uc~statement-intake.exclusive-schema-declarer~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~dba~1`

Needs: scn

### replicated-write-pinner

`uc~statement-intake.replicated-write-pinner~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~client-application~1`

Needs: scn

### exclusive-write-submitter

`uc~statement-intake.exclusive-write-submitter~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~client-application~1`

Needs: scn

### schema-lister

`uc~statement-intake.schema-lister~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~dba~1`
- `act~client-application~1`

Needs: scn

### long-read-runner

`uc~statement-intake.long-read-runner~1`

Status: proposed

Covers:
- `bp~build-and-run-an-event-sourced-application~1`
- `act~client-application~1`
- `act~analyst~1`

Needs: scn
