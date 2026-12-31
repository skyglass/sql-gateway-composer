# Run Franchise Row, a Sixth Demo Where One Recipe Book Feeds Many Kitchens

**Milestone:** OS-2

## Goal

Show in five minutes how the gateway scales out by **sharding**: every client's data lives in the shard of its
`client_id`, each shard in a database of its own, and every shard is replicated like any other replicable
schema. All clients share one schema, because they build their domain model from one shared library. The demo uses a
metaphor that everyone knows: a row of restaurant franchises that cook from the same recipe book (maintainer,
2026-12-12).

> The recipe book is the shared domain-model library. A franchise is a `client_id` shard. A kitchen is the
> database that holds a shard's schema. A till is a client application. Two tills of the same franchise cook in
> the same kitchen; a till of another franchise cooks in another kitchen, from the same recipe book.

Sharding pays off once the gateway scales (OS-2), but its demo is set now, so that the earlier issues keep it possible.

**Data through the gateway (maintainer, 2026-12-27):** the demo creates its data through the gateway, unless a step
needs otherwise, and writes and reads with the annotations of Semantic Graph Composer wherever they can express the
query; native SQL stays for the analytical cases the annotations do not cover.

## Design (proposed, to be confirmed with the maintainer)

* **The metaphor, one term each** (the demo's glossary maps it onto the product's terms):

  | Franchise Row | Product | Owner |
  |---|---|---|
  | the recipe book | the shared domain-model library: the annotated aggregates every client builds on | this issue, then `publish-the-shared-domain-model-as-a-versioned-library` |
  | a franchise | a `client_id` shard | this issue |
  | a kitchen | the database that holds a shard's schema | ADR-194, ADR-177 |
  | the franchise register | the shard map: which shard lives in which database and schema | this issue |
  | a till | a client application, logging in with its own token | ADR-58, ADR-61 |
  | the kitchen's backup across town | a shard's replicable schema, replicated to its subscriber | `replicate-a-replicable-schema-to-a-subscriber-database` |

* **The story**, with three clients: `till-1` and `till-3` of the franchise *Harbor* (`client_id` `harbor`), and
  `till-2` of the franchise *Uptown* (`client_id` `uptown`):
  1. **One recipe book.** All three tills are built from the same library, `franchise-row-model`: the same
     aggregates, the same annotations, and so the same generated tables (`regenerate-the-domain-model`).
  2. **Same franchise, same kitchen.** `till-1` and `till-3` log in through the same gateway. The gateway reads their
     `client_id` from their tokens and routes both to the *Harbor* kitchen: the same database and schema. An order
     placed at `till-1` is on `till-3`'s screen at once.
  3. **Another franchise, another kitchen.** `till-2` logs in through the same gateway and lands in the *Uptown*
     kitchen, another database with the same schema. It sees none of *Harbor*'s orders, and *Harbor*'s tills see none
     of *Uptown*'s.
  4. **Each kitchen has its backup.** Every kitchen's schema is replicable and replicated to its own subscriber, with
     the chained checksum of every transaction. Sharding splits the data between databases; replication copies each
     part: partitioning with replication, every part on at least two servers.
  5. **A kitchen burns down.** The *Harbor* kitchen's database stops. *Harbor*'s tills cannot write until its backup is
     promoted (`promote-a-subscriber-when-the-reference-is-down`); *Uptown* never notices. Then *Harbor* cooks again in
     the promoted kitchen, with nothing acknowledged lost.
  6. **No order for two franchises.** A till tries to move an order from *Harbor* to *Uptown* in one transaction. The
     gateway refuses it with an error code and a mitigation: a transaction stays inside one franchise, and work across
     franchises goes through events, never through a distributed transaction.
  7. **A till cannot walk into the wrong kitchen.** `till-2` tries to read *Harbor*'s schema directly. The gateway
     routes only by the signed `client_id` of the token, and *Harbor*'s database grants nothing to *Uptown*'s login:
     the database refuses, as it would without the gateway (ADR-58).
  8. **The register is shown.** CloudBeaver (`use-dbeaver-and-cloudbeaver-with-sgc-jdbc`) shows the shard map, the two
     kitchens with the same tables and different rows, and each kitchen's checksum next to its backup's.
* **Sharding, in the product:**
  * the shard of a client is derived from its `client_id`, read from a claim of its own token, never from a value
    the client sends unsigned;
  * the shard map assigns each shard a database and schema; it is configuration that every gateway instance reads
    from its snapshot (ADR-194, ADR-52), kept in plain SQL tables until phase 3 and as a composer aggregate afterwards
    (ADR-77);
  * one statement router decides the route (ADR-177): the shard map chooses the database before the schema
    configuration chooses its reference or subscriber (`route-reads-to-subscribers-and-writes-to-the-reference`);
  * each shard's schema is a replicable schema of its own, with its own transaction log, positions, and checksum
    chain (ADR-160, ADR-189);
  * **placement by a map, not by a hash:** the shard map is a directory, so many franchises can share one database (one
    database server hosts many databases), a large franchise can get its own, and a shard moves by changing one
    entry, never by re-hashing every key (as ADR-197 argues for partition groups);
  * **a transaction stays in one shard:** all of a client's rows live in one database, so the database keeps ACID
    and referential integrity inside it; a transaction that would touch two shards is refused with an error code
    and a mitigation, and work across shards runs as events and compensations, never as a distributed transaction;
  * **consistency, said per path:** writes and the reads that follow them go to the shard's reference database
    (read-your-writes, `route-reads-to-subscribers-and-writes-to-the-reference`); a read routed to a subscriber may lag
    and says so; when a shard's reference is down, that shard refuses writes until its subscriber is promoted
    (consistency before availability, per shard), and every other shard keeps working;
  * **the shard map is configuration that must never be stale for a write:** every instance reads it from its
    snapshot (ADR-194), and each shard's database records which shard it holds, so a write that a stale map
    sends to the wrong database is refused there (fencing) instead of being applied;
  * **a shard, with partitions inside it:** the client's shard chooses the database; inside it, the partitions of
    ADR-138, derived from the aggregate root, order the transactions. "Shard" is used only for the split by `client_id`,
    "partition" only for ADR-138's, so the two are never confused.
* **The shared library:** the demo's aggregates and their annotations move into a module of their own,
  `franchise-row-model`, which every till depends on; the composer generates the same schema and repositories from it
  in each till's build (ADR-72). Publishing it outside this repository, and its versions, belong to
  `publish-the-shared-domain-model-as-a-versioned-library`.
* **Model elements** (`derive-the-domain-model-from-acceptance-criteria`, listed, not written):
  * the demo's aggregates `Order` (commands `PlaceOrder`, `ServeOrder`, `CancelOrder`; events `OrderPlaced`,
    `OrderServed`, `OrderCancelled`) and `MenuItem` (commands `AddMenuItem`, `ChangePrice`; events `MenuItemAdded`,
    `PriceChanged`), each with the field `clientId` that names its shard;
  * the gateway's shard map: a shard placement per shard (`PlaceShard`; `ShardPlaced`), a plain SQL
    table until phase 3, an aggregate afterwards (ADR-77);
  * a shard key marker on an aggregate's field, so that the composer knows which field holds the shard
    (`annotate-the-domain-model`): a new annotation, so an ADR is needed before it is written.
* **Decisions to write first, `Status: proposed`:** sharding by a token claim; the shard map's place in the statement
  router; the shard key annotation. The reference project has no sharding by tenant (only a study of federated
  deployments), so these are this project's own.
* **Not in this issue:** moving a shard to another database while clients work (rebalancing); queries across
  shards (an analyst over every franchise), which belong in a read model that merges every shard's events
  (CQRS), not in a query that fans out to every database; a franchise too large for one database, which a key of
  `client_id` alone cannot split; a shard on another database provider (Iceberg, ADR-154), which the shard map can
  name later because the provider is pluggable; and a client that belongs to several shards. Each becomes a
  backlog issue of its own when the demo shows the need.
* **Security:** touches `affects_authentication_authorization.md` (routing by the token's signed `client_id` claim,
  and each shard's grants), `data_at_rest_pii_and_local_persistence.md` (a client's data stays in its shard's
  database), `affects_infrastructure_or_configuration.md` (the shard map), and `availability_and_failure_handling.md`
  (a kitchen that is down stops only its own franchise). New threat to record and mitigate: a client reaches another
  shard's data by a forged or missing `client_id`, mitigated by routing only from the signed claim, refusing a login
  without it, and the database's own grants per shard.

## Dependencies

* `replicate-a-replicable-schema-to-a-subscriber-database`
* `verify-every-replicated-transaction-by-a-chained-checksum`
* `route-reads-to-subscribers-and-writes-to-the-reference`
* `authorize-clients-with-keycloak-roles-and-postgresql-grants`
* `save-and-load-an-aggregate-with-a-generated-repository`
* `run-several-gateway-instances-with-one-replication-leader`
* `manage-the-database-connections-of-replicable-schemas`
* `promote-a-subscriber-when-the-reference-is-down`

## Demo Slice (Rewind Bank)

None: Franchise Row is a demo of its own. Rewind Bank's branches could later be shards in the same way.

## Acceptance Criteria

* Two clients with the same `client_id` reach the same database and schema through the same gateway, and each sees
  the other's writes.
* A client with another `client_id` reaches another database with the same schema, and sees none of the first
  shard's data, nor they its data.
* The shard is taken only from the signed claim of the client's token; a login without the claim is refused with an
  error code and a mitigation.
* A client that addresses another shard's schema directly is refused by that database's grants.
* Every shard's schema is replicated to its subscriber with a chained checksum per transaction.
* When a shard's reference database is down, only that shard refuses writes, until its subscriber is promoted;
  the other shards keep working.
* A transaction that touches two shards is refused with an error code and a mitigation.
* A write that reaches a database not holding its shard, for example through a stale shard map, is refused there.
* A client reads its own writes; a read from a subscriber that lags is marked as such.
* Every client builds its model from the one shared library, and the composer generates the same tables in every
  shard's database.
* Every gateway instance routes by the same shard map, read from its snapshot.
* A five-minute walkthrough in the user guide, with the franchise terms and the product terms side by side.

## Tasks

- [ ] Write the ADRs of sharding by a token claim, the shard map in the statement router (placement by a map, fencing,
  one shard per transaction), and the shard key annotation, `Status: proposed`.
- [ ] Write the demo's glossary and story in `doc/demo/franchise-row/`.
- [ ] Extract the demo's aggregates and annotations into the module `franchise-row-model`, and generate each till's
  model from it with `regenerate-the-domain-model`.
- [ ] Write the end-to-end scenario and its test, `pending` until its dependencies are done.
- [ ] Write the walkthrough.
