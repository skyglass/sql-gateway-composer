# Run Shared Pantry, a Seventh Demo Where Partner Kitchens Share Only What They Agreed To

**Milestone:** OS-2

## Goal

Extend Franchise Row (`run-franchise-row-a-sixth-demo-where-one-recipe-book-feeds-many-kitchens`) by one global
database: every client keeps its own data in its own shard, and all clients also read and write one shared schema in a
global database of its own. What a client writes there is seen only by the clients it collaborates with: business
partners share some data with each other, and nobody else sees it (maintainer, 2026-12-12).

> The franchises of Franchise Row open a shared pantry across town. A kitchen that has surplus puts it on the pantry's
> shelf, but only its partner kitchens can see that shelf and take from it. When a partnership ends, the shelf closes
> for that partner; what was already taken stays recorded.

**Data through the gateway (maintainer, 2026-12-27):** the demo creates its data through the gateway, unless a step
needs otherwise, and writes and reads with the annotations of Semantic Graph Composer wherever they can express the
query; native SQL stays for the analytical cases the annotations do not cover.

## Design (proposed, to be confirmed with the maintainer)

* **The metaphor, one term each** (the demo's glossary maps it onto the product's terms):

  | Shared Pantry | Product | Owner |
  |---|---|---|
  | a kitchen | the client's own shard: its database and schema | `run-franchise-row-a-sixth-demo-where-one-recipe-book-feeds-many-kitchens` |
  | the shared pantry | the global database, holding the shared schema `pantry` | this issue |
  | a partnership | the agreement of two clients to share, the only thing that opens a shelf | this issue |
  | a shelf | the rows one client shares, visible only to its partners | this issue |
  | the pantry's backup | the shared schema, replicable and replicated to its subscriber | `replicate-a-replicable-schema-to-a-subscriber-database` |

* **The story**, with the franchises *Harbor* (`till-1`, `till-3`), *Uptown* (`till-2`), and a third one, *Seaside*
  (`till-4`):
  1. **Own kitchens, one pantry.** Every till writes its orders into its own shard, as in Franchise Row. All of them
     also reach the schema `pantry` through the same gateway, which routes it to the global database.
  2. **A partnership.** *Harbor* proposes a partnership to *Uptown*, and *Uptown* accepts. *Seaside* is not asked.
  3. **Sharing surplus.** *Harbor* offers 20 kg of flour on its shelf. `till-2` of *Uptown* sees the offer and claims
     it; `till-4` of *Seaside* sees no offer at all, also when it queries `pantry` directly in SQL.
  4. **Both partners write.** *Uptown* answers with an offer of its own; *Harbor* sees it. A shelf is written only by
     its owner, and a claim only by a partner.
  5. **One place per transaction.** A till tries to place an order in its kitchen and claim an offer in the pantry in
     one transaction. The gateway refuses it with an error code and a mitigation; the claim is made in the pantry, and
     the kitchen books it from the pantry's event, once, by its idempotency key (ADR-115 to ADR-118).
  6. **The partnership ends.** *Harbor* ends it. From that commit on, *Uptown* sees none of *Harbor*'s offers, and its
     open claims are refused; the claims made before stay in the pantry's history.
  7. **Back in time.** An auditor asks who could see *Harbor*'s flour on a past day, and gets the answer from the
     partnership's history with one query as of that day.
* **Who sees what is decided by the database (ADR-58):** the shared schema's tables carry the owner's `client_id`, and
  PostgreSQL's row-level security policies show a row only to its owner and to the owner's current partners, from the
  signed `client_id` of the login and the partnership table. The gateway routes and filters nothing on its own; a
  client that bypasses the demo's application still sees only what the policies allow.
* **Routing:** the shard map of Franchise Row gets one more entry, a global placement: the schema `pantry` lives in the
  global database for every client, whatever its shard. A transaction stays in one place, the client's shard or the
  pantry, as Franchise Row's rule of one shard per transaction says.
* **Consistency:** the pantry is one reference database with its subscriber, so its writes are ordered and consistent
  across all partners; a partnership that ends is effective from its commit, for every instance of the gateway, because
  the policies read it in the same database and transaction as the shelves.
* **Model elements** (`derive-the-domain-model-from-acceptance-criteria`, listed, not written):
  * the aggregate `Partnership` (commands `ProposePartnership`, `AcceptPartnership`, `EndPartnership`; events
    `PartnershipProposed`, `PartnershipAccepted`, `PartnershipEnded`), with the two `client_id`s;
  * the aggregate `Offer` (commands `PublishOffer`, `ClaimOffer`, `WithdrawOffer`; events `OfferPublished`,
    `OfferClaimed`, `OfferWithdrawn`), owned by one `client_id`, claimable only by its partners;
  * the process that books a claimed offer in the claiming kitchen from `OfferClaimed`;
  * the global placement in the shard map.
  These belong to the shared library of `publish-the-shared-domain-model-as-a-versioned-library`, in a bounded
  context of their own (ADR-126), separate from the kitchens' context.
* **Not in this issue:** sharing within a group of clients, with tables only a group writes and subscribes to
  (`run-guild-hall-an-eighth-demo-where-only-a-guilds-members-stock-and-watch-its-shelves`), sharing only some fields of
  a row, a
  global database per region, and sharing across gateways of different operators; each becomes a backlog issue of its
  own when the demo shows the need.
* **Security:** touches `affects_authentication_authorization.md` (row-level policies by partnership, from the signed
  `client_id`), `introduces_or_modifies_sensitive_data_handling_security_relevant_processing_or_data_access_behavior.md`
  (data shared between clients), `data_at_rest_pii_and_local_persistence.md` (what is shared stays in the global
  database only), and `accountability_compliance_and_auditability.md` (who could see what, and when). New threat to
  record and mitigate: a client reads another client's shared rows without a partnership, through a missing policy, a
  forged `client_id`, or a partnership that has ended, mitigated by policies in the database on every shared table, a
  build check that refuses a shared table without a policy, the signed claim, and the partnership read in the same
  transaction.

## Dependencies

* `run-franchise-row-a-sixth-demo-where-one-recipe-book-feeds-many-kitchens`
* `publish-the-shared-domain-model-as-a-versioned-library`
* `authorize-clients-with-keycloak-roles-and-postgresql-grants`

## Demo Slice (Rewind Bank)

None: Shared Pantry is a demo of its own.

## Acceptance Criteria

* Every client reaches its own shard and the one shared schema in the global database through the same gateway.
* A row a client shares is seen and claimed only by its current partners, also through direct SQL; other clients see
  nothing.
* A shared row is changed only by its owner.
* A transaction that touches both a client's shard and the shared schema is refused with an error code and a
  mitigation; a claim reaches the claiming kitchen once, through its event.
* When a partnership ends, the former partner sees none of the shared rows from that commit on, and earlier claims stay
  in the history.
* Who could see a shared row at a past time is answered with one query as of that time.
* The shared schema is replicated to its subscriber with a chained checksum per transaction.
* A five-minute walkthrough in the user guide, with the pantry terms and the product terms side by side.

## Tasks

- [ ] Write the ADRs of the global placement in the shard map and of sharing by row-level policies, `Status:
  proposed`.
- [ ] Write the demo's glossary and story in `doc/demo/shared-pantry/`.
- [ ] Add the partnership and offer context to the shared library, and generate its model with
  `regenerate-the-domain-model`.
- [ ] Write the end-to-end scenario and its test, `pending` until its dependencies are done.
- [ ] Write the walkthrough.
