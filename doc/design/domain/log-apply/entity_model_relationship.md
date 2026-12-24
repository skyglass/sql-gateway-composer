# Log Apply Entity Model

The entities of the log apply bounded context ([model](model.md)); the aggregate boundaries of all contexts and the references between them are in the global [Entity Model](../entity_model_relationship.md).

## Aggregate Boundaries

```mermaid
flowchart LR
    subgraph apply_module["apply"]
        direction TB
        subgraph target_aggregate["Aggregate Root: APPLY_TARGET"]
            APPLY_TARGET["APPLY_TARGET<br/>Root Entity"]
            TARGET_STATE["STATE<br/>APPLYING | HALTED"]
            APPLY_TARGET --> TARGET_STATE
        end
        APPLY_RUN["APPLY_RUN<br/>Aggregate Root"]
        FAILURE["FAILURE<br/>Category + Redacted Reason"]
        APPLY_RUN --> FAILURE
    end
    subgraph postgresql_target["each PostgreSQL target"]
        APPLY_POSITION["APPLY_POSITION<br/>Applied Position"]
    end
    APPLY_RUN -. "target_id" .-> APPLY_TARGET
    APPLY_TARGET -. "applies to" .-> APPLY_POSITION
    subgraph buffered_apply["buffered schemas"]
        BUFFERED_BATCH["BUFFERED_APPLY_BATCH<br/>Value Object (consecutive transactions, log order)"]
    end
    subgraph reference_database["the reference database"]
        BUFFERED_POSITION["BUFFERED_APPLY_POSITION<br/>Applied Position per Schema Log"]
        BUFFERED_DEAD_LETTER["BUFFERED_DEAD_LETTER<br/>Transaction + SQLSTATE + Message + Writes"]
        BUFFERED_BATCH_STATISTICS["BUFFERED_BATCH_STATISTICS<br/>Positions + Counts per Committed Batch"]
    end
    subgraph instance_group_state["the instance group's state"]
        REFERENCE_EXCLUSION["REFERENCE_EXCLUSION<br/>Value Object (dead-lettered position per log)"]
    end
    FOLLOWER_HALT["FOLLOWER_HALT<br/>Value Object (position + SQLSTATE)"]
    BUFFERED_DEAD_LETTER -- "is excluded by" --> REFERENCE_EXCLUSION
    REFERENCE_EXCLUSION -. "skipped by every follower" .-> BUFFERED_POSITION
    BUFFERED_BATCH -- "stops a follower at" --> FOLLOWER_HALT
    BUFFERED_BATCH -- "commits with" --> BUFFERED_POSITION
    BUFFERED_BATCH -- "keeps a refused transaction as" --> BUFFERED_DEAD_LETTER
    BUFFERED_BATCH -- "records in its commit" --> BUFFERED_BATCH_STATISTICS
```

## Entities

`APPLY_TARGET` and `APPLY_RUN` are tables in the configuration database; they reference the log only by position and transaction ID. `APPLY_POSITION` is the one table the product keeps in every PostgreSQL target.

```mermaid
erDiagram
    APPLY_TARGET ||--o{ APPLY_RUN : "is applied by"

    APPLY_TARGET {
        varchar target_id PK
        varchar kind
        varchar connection_name
        bigint baseline_position
        varchar state
        bigint halted_position
        varchar failure_category
        varchar postgresql_error_code
    }
    APPLY_RUN {
        uuid run_id PK
        varchar target_id FK
        varchar instance
        bigint from_position
        bigint to_position
        int transaction_count
        varchar outcome
        varchar failure_category
        varchar redacted_reason
        timestamp started_at
        timestamp finished_at
    }
```

`APPLY_POSITION` lives in each PostgreSQL target, not in the configuration
database:

| Column | Description | Data Type |
|--------|-------------|-----------|
| `TARGET_ID` | Target the row belongs to | `VARCHAR`, primary key |
| `"POSITION"` | Applied position (quoted: `POSITION` is a PostgreSQL function name) | `DECIMAL(19)` |
| `TRANSACTION_ID` | Last applied log transaction | `VARCHAR` |

### APPLY_TARGET

| Attribute | Description | Data Type | Validation Rules |
|-----------|-------------|-----------|------------------|
| target_id | Target name, for example `primary` or `dr` | String | Primary key |
| kind | Target kind | Enum (`PRIMARY`, `REPLAY`) | One `PRIMARY` |
| connection_name | Name of the configured PostgreSQL connection | String | Credentials come from external secrets, never from this table |
| baseline_position | Position the target's data starts at | Long | `0` for `PRIMARY`; ≤ log head at registration |
| state | Apply state | Enum (`APPLYING`, `HALTED`) | `HALTED` only with a halted position |
| halted_position | First position of the failing log transaction | Long / null | Set while `HALTED` |
| failure_category, postgresql_error_code | Halt cause | Enum / String / null | Set while `HALTED` |

### APPLY_RUN

`APPLY_RUN` is the retained authoritative record of an apply attempt and the
input to rebuilding `APPLY_HISTORY_ENTRY`; it is not itself a read-model row.

| Attribute | Description | Data Type | Validation Rules |
|-----------|-------------|-----------|------------------|
| from_position, to_position | Applied range | Long | Contiguous with the previous run |
| transaction_count | Log transactions applied | Integer | ≥ 0 |
| outcome | Result | Enum (`APPLIED`, `FAILED`, `HALTED`) | Required once finished |
| failure_category | Failure kind | Enum (`TRANSIENT`, `AUTHORIZATION`, `REJECTED`) / null | Set for `FAILED` and `HALTED` |
| redacted_reason | Failure text | String / null | No SQL text, parameters, or credentials |
