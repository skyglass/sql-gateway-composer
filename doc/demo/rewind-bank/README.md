# Rewind Bank

The demo and driving example of SQL Gateway Composer: a small bank in which customers open accounts, deposit,
withdraw, transfer money to each other, and earn interest. Every OS-1 issue delivers its slice of Rewind Bank first,
and the product is built from what Rewind Bank needs (`doc/design/testing_strategy.md`).

**Data through the gateway (maintainer, 2026-12-27):** Rewind Bank creates its data through the gateway, unless a step
needs otherwise, and writes and reads with the annotations of Semantic Graph Composer wherever they can express the
query; native SQL stays for the analytical cases the annotations do not cover.

## The story

1. **Bank:** Anna opens `acc-42`, deposits 100, and transfers 50 to Bob's `acc-7`; month-end interest is 10%.
2. **Back in time:** what was Anna's balance before Tuesday's transfer? One SQL query, or `replay(id, upTo)`.
3. **A cascading correction:** the deposit was 1000, not 100. The bank corrects it; the transfer and the interest are
   replayed, and Anna has 1045 instead of 55. What the bank believed before stays readable.
4. **Dead letters:** the opposite mistake (1000 recorded instead of 100) makes a later withdrawal overdraw. It is
   parked, with every later event of the account, for an administrator to allow an overdraft or reverse it. Refused
   feed messages and undeliverable channel events are dead letters too.
5. **Replication:** every step reaches `pg-replica`, with a chained checksum; a direct write there is detected.
6. **Two clients:** `bank-app` uses the generated repositories; `payments-feed` sends event-sourcing messages, and
   writes its card authorizations into `card_feed` asynchronously: each is answered once it is durable in the
   gateway's write log, Ben's report reads them after the apply, and one with a broken amount waits for Ada as a dead
   letter while the later ones are applied. A Python reconciliation script and a Go settlement tool write into
   `card_feed` too, each with its own driver, synchronously or asynchronously per transaction.
7. **Evolution:** version 2 adds a currency; version 1 readers and messages keep working.
8. **Scale:** `bank-app` runs on as many nodes as the developer configures, behind the gateway (one instance in OS-1,
   several from OS-2).
   Consumer groups split their work across the nodes, and writes run in parallel without table locks.
9. **Fast reads, cheap rewinds:** every balance, card, and report is read from generated current, history, or
   typed event tables; snapshots keep loads, rewinds, and corrections fast on accounts with long histories.
10. **Actors:** each account and transfer is an actor on one node, with its own mailbox and its own month-end
    interest deadline; a killed node loses no command.
11. **Nothing unprocessed:** every consumer group retries by its policy, then routes to a dead-letter channel
    where an administrator decides, as often as needed; every effect happens once, and reconciliation proves that
    no event was left behind.
12. **The gateway coordinates:** a new `bank-app` node registers and gets its share; a paused node is fenced; the
    gateway's own replication lifecycles are actors that survive its restart.
13. **Any tool:** an analyst opens the bank in CloudBeaver through the product's JDBC driver.
14. **Data products:** the analyst finds the bank's data products in `sgc_catalog`, reads
    `reporting_published.daily_balances` with its freshness, asks for Anna's balance as of the 1st as known on the 5th,
    and after Anna asks to be forgotten, sees her name read as forgotten everywhere, in the replica too.

## A scalable client application

Rewind Bank shows how an application built with the annotations scales out.

* **Nodes.** `bank-app` is stateless (ADR-100). The developer sets its number of nodes, for example
  `replicas: 3` in Docker Compose or `--scale bank-app=5`. Nodes need no list of each other: they meet through their
  claims in the database.
* **Consumer groups.** `@ConsumerGroup` puts handlers into groups that each receive every event once (ADR-103):

  | Consumer group | Handlers | Segments | Effect |
  |---|---|---|---|
  | `transfers` | `TransferProcess` (`@ProcessManager`) | 16 | moves the money |
  | `statements` | `statement-worker` | 16 | writes statements; replayable |
  | `summaries` | `account-summary` | 4 | keeps the per-customer summary; replayable |
  | `notifications` | `customer-notifier` (`@SkipOnReplay`) | 4 | notifies customers, never twice |

  Each node claims a share of every group's segments; when a node starts or stops, the claims rebalance. Every
  segment count divides the 64 partitions, so a segment reads only its own partitions
  (`order-client-transactions-in-partitions-of-their-aggregate-roots`).
* **Bounded contexts.** The bank has three contexts, `accounts`, `transfers`, and `notifications`, each with its own
  schema and its own slice of the Event API. They work as microservices would, inside one application
  (`constr~contexts-work-as-microservices~1`, [context map](context_map.md)). The model was derived from the scenarios
  by an [event-storming timeline](event_storming.md) (ADR-122).
* **Commands.** `CommandGateway` routes a command to the node that owns its account's segment (ADR-106), where the
  account's actor runs it (ADR-111), so commands of one account run one after the other and do not conflict; the
  expected version stays the guarantee.
* **Writes without table locks.** Every save locks only its own stream's rows. A conflict on the same account is
  refused by its expected version and retried. Processors read in commit order up to the visibility horizon instead of
  locking the event table (ADR-104). A save that spans accounts locks in hash-key order (ADR-105).
* **The gateway.** Sessions run in parallel on three instances in one Raft group in OS-1 (`run-one-raft-group-over-the-gateways-instances`), and on partition groups spread over the instances from OS-2 (`run-several-gateway-instances-with-one-replication-leader`). Connections are pooled per login, reads go to the replica, and writes go
  to the reference (ADR-84 to ADR-86).
* **The driver.** `bank-app`, `payments-feed`, and CloudBeaver connect with `jdbc:sgc://gw-1:8765/bank`, and from OS-2 with
  `jdbc:sgc://gw-1:8765,gw-2:8765/bank`. The driver speaks the gateway's own protocol over WebSocket, logs in with a token or the client's
  secret, and fails over between gateway instances (ADR-153).

## Layout

* [feature.md](feature.md) and the requirements under [requirements/](requirements/), one `scenarios.feature` each
* [model.md](model.md): the aggregates, commands, events, and rules the composer generates the model from (ADR-82)
* [glossary.md](glossary.md), [entity_model_relationship.md](entity_model_relationship.md)
* [domain/](domain/): the `dom` items and the rule scenarios of `Account` and `Transfer` (ADR-41)

Each scenario carries the test levels that run it: `@domain`, `@integration`, `@component` (ADR-97).
