# Run Guild Hall, an Eighth Demo Where Only a Guild's Members Stock and Watch Its Shelves

**Milestone:** OS-2

## Goal

Extend Shared Pantry (`run-shared-pantry-a-seventh-demo-where-partner-kitchens-share-only-what-they-agreed-to`) from
partners to **consumer groups**: a global table belongs to a consumer group, and only the clients that belong to that
group may write into it and subscribe to its changes. Access is role-based: each consumer group is a database role, a
client belongs to it by its role's membership, and the database decides every write and every read (maintainer,
2026-12-12).

> The pantry's shelves are now run by guilds. The bakers' guild stocks and watches the flour shelf, the butchers' guild
> the meat shelf. A kitchen in the bakers' guild may put flour on the shelf and hears of every new sack; a kitchen
> outside it can neither stock the shelf nor listen to it. A kitchen may belong to several guilds.

**Data through the gateway (maintainer, 2026-12-27):** the demo creates its data through the gateway, unless a step
needs otherwise, and writes and reads with the annotations of Semantic Graph Composer wherever they can express the
query; native SQL stays for the analytical cases the annotations do not cover.

## Design (proposed, to be confirmed with the maintainer)

* **The metaphor, one term each** (the demo's glossary maps it onto the product's terms):

  | Guild Hall | Product | Owner |
  |---|---|---|
  | a guild | a consumer group: a database role without login, and the subscription of its members | this issue, ADR-115 |
  | membership of a guild | the client's role is a member of the group's role | this issue, ADR-58, ADR-145 |
  | a guild's shelf | a global table that only the group's role may write and read | this issue |
  | hearing of a new sack | the group's channel of the table's events, consumed by each member with its own position | ADR-115 to ADR-118 |
  | the hall's register | the access topology: groups, their tables, their channels, and their members | this issue |

* **The story**, with the franchises of Franchise Row: *Harbor* and *Uptown* in the guild `bakers`, *Seaside* and
  *Harbor* in the guild `butchers`; *Harbor* belongs to both:
  1. **Two guilds, two shelves.** The global schema `pantry` holds `flour_lots`, owned by `bakers`, and `meat_lots`,
     owned by `butchers`.
  2. **Members stock their shelf.** *Uptown* puts 50 kg of flour on `flour_lots`. *Seaside* tries the same and is
     refused by PostgreSQL with SQLSTATE `42501`, passed through unchanged, because its role is not a member of
     `bakers`.
  3. **Members hear of every change.** *Harbor* subscribes to the channel of `flour_lots` and to the channel of
     `meat_lots`, and receives each new lot once, in order. *Seaside*'s subscription to `flour_lots` is refused with an
     error code and a mitigation that names the group it needs.
  4. **A member that falls behind.** *Harbor*'s handler of flour lots fails on one lot. It is retried by the group's
     policy and then parked in the group's dead-letter channel; *Uptown*'s subscription is not held up (ADR-115).
  5. **Joining and leaving.** The DBA grants *Seaside*'s role membership in `bakers`: from that commit on it may stock
     flour, and its new subscription starts at the position it asks for, never before its membership. The DBA revokes
     *Uptown*'s membership: its next write is refused, and its subscription receives nothing committed after it left.
  6. **The register is shown.** CloudBeaver shows the groups, the tables each owns, the channels, the members, and,
     back in time, who belonged to which guild on a past day.
* **The access topology, role-based:**
  * a consumer group is a PostgreSQL role without login; its global tables grant `INSERT`, `UPDATE`, and `SELECT` to
    that role and to no client directly; within a table, Shared Pantry's row-level policies still decide whose rows a
    member sees;
  * a client belongs to a group because its login role is a member of the group's role, and the database alone decides
    each statement (ADR-58, ADR-61); the DBA grants and revokes that membership, as for every grant (ADR-145,
    maintainer, 2026-12-12), and the gateway grants nothing;
  * a subscription to a table's channel is admitted only for a member of the table's group, checked by the database
    with the client's own login when the subscription opens and again before each delivery, so that a member who left
    receives nothing committed after it left;
  * each member's subscription is a consumer of the group's channel with its own position, retry policy, and
    dead-letter channel, and every delivery carries an idempotency key (ADR-115 to ADR-118);
  * the topology (groups, their tables, their channels) is declared with SQL through the gateway (ADR-173), kept in
    plain SQL tables until phase 3 and as composer aggregates afterwards (ADR-77).
* **Model elements** (`derive-the-domain-model-from-acceptance-criteria`, listed, not written):
  * the aggregate `ConsumerGroup` (commands `FoundGroup`, `GrantTable`, `AdmitMember`, `DismissMember`; events
    `GroupFounded`, `TableGranted`, `MemberAdmitted`, `MemberDismissed`);
  * the aggregate `Subscription` per member and channel (commands `Subscribe`, `Acknowledge`, `Unsubscribe`; events
    `Subscribed`, `Acknowledged`, `Unsubscribed`), with its position;
  * the aggregates `FlourLot` and `MeatLot` of the demo, in the shared library's pantry context
    (`publish-the-shared-domain-model-as-a-versioned-library`).
* **Not in this issue:** a group's members splitting one position between them (load-balanced consumers), groups of
  groups, a group across gateways of different operators, and quotas per group; each becomes a backlog issue of its own
  when the demo shows the need.
* **Security:** touches `affects_authentication_authorization.md` (group roles, membership granted by the DBA, the
  check before each delivery), `impacts_external_interfaces_apis.md` (subscriptions), and
  `accountability_compliance_and_auditability.md` (who belonged to which group, and when). New threats to record and
  mitigate: a client writes into or listens to a group it does not belong to, through a grant to a client instead of
  the group, or a membership that has ended, mitigated by grants only from the DBA (ADR-145), a build check that
  refuses a grant on a group's table to anything but the group's role, and the database's check before each delivery;
  and a subscription that reveals events committed before a member joined, mitigated by starting no subscription before
  the membership's commit.

## Dependencies

* `run-shared-pantry-a-seventh-demo-where-partner-kitchens-share-only-what-they-agreed-to`
* `retry-failed-events-and-route-them-to-dead-letter-channels`
* `authorize-clients-with-keycloak-roles-and-postgresql-grants`

## Demo Slice (Rewind Bank)

None: Guild Hall is a demo of its own.

## Acceptance Criteria

* Only a member of a table's consumer group writes into that global table; any other client is refused by PostgreSQL
  with its own SQLSTATE, passed through unchanged.
* Only a member subscribes to the table's channel; any other client is refused with an error code and a mitigation that
  names the group.
* Each member receives every change of its group's tables once, in order, with its own position; a failing member is
  retried and dead-lettered without holding up the others.
* A client that belongs to several groups writes and subscribes in each of them.
* A member who leaves is refused its next write and receives nothing committed after it left; a member who joins
  receives nothing committed before it joined.
* Membership is granted and revoked only by the DBA (ADR-145); the gateway grants nothing, and a client never gains a
  group by anything it sends.
* Who belonged to which group at a past time is answered with one query as of that time.
* A five-minute walkthrough in the user guide, with the guild terms and the product terms side by side.

## Tasks

- [ ] Write the ADRs of consumer groups as database roles, membership granted by the DBA (ADR-145), and subscriptions
  checked before each delivery, `Status: proposed`.
- [ ] Write the demo's glossary and story in `doc/demo/guild-hall/`.
- [ ] Add the group, subscription, and lot aggregates to the shared library, and generate their model with
  `regenerate-the-domain-model`.
- [ ] Write the end-to-end scenario and its test, `pending` until its dependencies are done.
- [ ] Write the walkthrough.
