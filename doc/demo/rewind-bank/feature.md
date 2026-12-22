# Rewind Bank

`feat~rewind-bank~1`

The product ships Rewind Bank, a small event-sourced bank built only with the product's annotations, generated
repositories, and gateway, that shows every promise of the product on a domain anyone understands: accounts,
transfers, interest, travel back in time, corrections by replay, dead letters, replication, and evolution.

Status: proposed

Covers:
- `feat~sql-gateway-composer~1`

Needs: req, dom

## Requirements

| Requirement | First issue |
|-------------|-------------|
| [`req~rewind-bank.manage-accounts~1`](requirements/manage-accounts/requirement.md) Manage Accounts | `005.1` |
| [`req~rewind-bank.transfer-money-between-customers~1`](requirements/transfer-money-between-customers/requirement.md) Transfer Money Between Customers | `005.1` |
| [`req~rewind-bank.credit-interest~1`](requirements/credit-interest/requirement.md) Credit Interest | `005.1` |
| [`req~rewind-bank.save-every-change-as-events~1`](requirements/save-every-change-as-events/requirement.md) Save Every Change as Events | `007` |
| [`req~rewind-bank.show-a-balance-as-it-was~1`](requirements/show-a-balance-as-it-was/requirement.md) Show a Balance as it Was | `009` |
| [`req~rewind-bank.correct-a-wrong-deposit~1`](requirements/correct-a-wrong-deposit/requirement.md) Correct a Wrong Deposit | `023` |
| [`req~rewind-bank.park-events-that-a-correction-breaks~1`](requirements/park-events-that-a-correction-breaks/requirement.md) Park Events that a Correction Breaks | `023.1` |
| [`req~rewind-bank.replicate-every-transaction~1`](requirements/replicate-every-transaction/requirement.md) Replicate Every Transaction | `018` |
| [`req~rewind-bank.accept-payments-from-a-feed~1`](requirements/accept-payments-from-a-feed/requirement.md) Accept Payments from a Feed | `022` |
| [`req~rewind-bank.read-balances-from-the-replica~1`](requirements/read-balances-from-the-replica/requirement.md) Read Balances from the Replica | `020` |
| [`req~rewind-bank.open-the-bank-in-a-jdbc-tool~1`](requirements/open-the-bank-in-a-jdbc-tool/requirement.md) Open the Bank in a Jdbc Tool | `013.1` |
| [`req~rewind-bank.read-the-bank-fast~1`](requirements/read-the-bank-fast/requirement.md) Read the Bank Fast | `006.3` |
| [`req~rewind-bank.rewind-long-accounts-from-snapshots~1`](requirements/rewind-long-accounts-from-snapshots/requirement.md) Rewind Long Accounts from Snapshots | `009.7` |
| [`req~rewind-bank.run-every-account-as-an-actor~1`](requirements/run-every-account-as-an-actor/requirement.md) Run Every Account as an Actor | `014.3` |
| [`req~rewind-bank.credit-interest-on-a-durable-deadline~1`](requirements/credit-interest-on-a-durable-deadline/requirement.md) Credit Interest on a Durable Deadline | `014.4` |
| [`req~rewind-bank.never-lose-a-bank-event~1`](requirements/never-lose-a-bank-event/requirement.md) Never Lose a Bank Event | `010.4` |
| [`req~rewind-bank.watch-for-fraud-with-an-actor~1`](requirements/watch-for-fraud-with-an-actor/requirement.md) Watch for Fraud with an Actor | `014.3` |
| [`req~rewind-bank.let-the-gateway-coordinate-the-bank~1`](requirements/let-the-gateway-coordinate-the-bank/requirement.md) Let the Gateway Coordinate the Bank | `022.1` |
| [`req~rewind-bank.add-a-currency-without-breaking-older-clients~1`](requirements/add-a-currency-without-breaking-older-clients/requirement.md) Add a Currency Without Breaking Older Clients | `021` |
| [`req~rewind-bank.serve-many-customers-in-parallel~1`](requirements/serve-many-customers-in-parallel/requirement.md) Serve Many Customers in Parallel | `014.1` |
| [`req~rewind-bank.feed-card-authorizations-asynchronously~1`](requirements/feed-card-authorizations-asynchronously/requirement.md) Feed Card Authorizations Asynchronously | `014.7` |
| [`req~rewind-bank.write-the-card-feed-from-three-clients~1`](requirements/write-the-card-feed-from-three-clients/requirement.md) Write the Card Feed from Three Clients | `014.8` |
| [`req~rewind-bank.fetch-the-year-end-report-later~1`](requirements/fetch-the-year-end-report-later/requirement.md) Fetch the Year-End Report Later | `014.9` |
| [`req~rewind-bank.see-a-direct-change-of-an-account~1`](requirements/see-a-direct-change-of-an-account/requirement.md) See a Direct Change of an Account | `013.5` |
| [`req~rewind-bank.create-the-bank-schema-exclusively~1`](requirements/create-the-bank-schema-exclusively/requirement.md) Create the Bank Schema Exclusively | `033.1` |
