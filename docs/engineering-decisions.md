# Engineering decision worksheet

**Status** — Phases 1 and 2 are implemented. Checkout, optimized allocation, recovery and event integrations are proposals for review.

## Deployment and ownership

Compose currently runs one modular monolith. A later deployment will run two stateless replicas behind a load balancer. Both will use PostgreSQL as the authority for inventory, reservations, orders, idempotency records and checkout progress. Replica-local state cannot establish ownership. Introduce packages under `com.sahaaya` as behavior arrives: inventory, reservation, checkout, allocation, payment, idempotency, recovery, outbox, events, intelligence, observability, config and common. Keep feature-specific rules with their owning feature.

## Inventory under contention

For each (SKU, node), **initial = available + reserved + sold**. Available includes protected safety stock and means unreserved, unsold physical units. All counters must remain non-negative. Assume fixed initial inventory during an evaluation run. A new online hold of q positive units requires available − q ≥ safety stock. Record the hold's owner and quantity alongside the counter transfer in one transaction. Aggregate duplicate lines first. Reject the entire basket if any line fails.

| Choice for review | Benefit | Cost |
| --- | --- | --- |
| Lock affected rows with SELECT FOR UPDATE, validate, then write | Can inspect several balances and capacity together | More reads and time waiting on popular rows |
| Guard each atomic update with the availability predicate and require one affected row | Fewer database round trips for a predetermined plan | A late miss rolls back earlier line updates and may require replanning |

**Implemented choice.** Use PostgreSQL READ COMMITTED and lock every candidate inventory row with `ORDER BY i.sku_id, i.node_id FOR UPDATE OF i`. SKU IDs, node IDs and the membership of the candidate set are stable during reservation processing. Warehouse and store rows, the SKU catalogue and inventory positions are provisioned in advance. Replenishment, physical-store sales and catalogue mutation are outside this phase. The query waits for conflicting writers, reads their committed balances after the wait, and holds all locks through commit. With fixed keys there are no newly eligible rows to discover or acquire out of order. Every reserving transaction sees an authoritative balance for each row it may update. A later feature that creates candidate rows during reservation processing must revisit this argument.

Normalize before entering a Spring-managed transaction. Reject missing or empty carts, more than 100 raw lines, invalid IDs and non-positive quantities. A normalized SKU request and each stored quantity fit a signed 32-bit integer (0 through 2,147,483,647 for counters, 1 through 2,147,483,647 for requests and holds). Java checks duplicate additions with `Math.addExact`. The SQL conservation check widens the first addend to bigint. A guarded transfer cannot overflow the reserved counter because reserved plus the transferable quantity is at most the initial quantity.

Check catalogue membership inside the transaction. A known SKU without inventory has insufficient stock. Plan from the locked positions in ascending SKU and node order. At each node take the lesser of unmet demand and available minus safety stock. Reject any remaining demand before writing. Update the selected rows with a positive-quantity and surplus predicate, require one changed row per transfer, then insert the HELD header and exact ownership lines. One database wall-clock sample after locking and transfers sets creation and the five-minute deadline. Transaction start time would shorten the hold after a lock wait. The internal reserve method propagates business rejections. The HTTP write path records terminal planning rejections in the idempotency ledger. Unexpected write failures propagate out of both transaction boundaries.

For L input lines, S distinct SKUs and R candidate rows, normalization costs O(L log S). The Java pass over locked rows costs O(R log S) with the ordered demand map. The query may also sort R rows. The service materializes O(S + R) data and issues one guarded update per selected position. Hot SKUs serialize even when different nodes could supply two baskets. Disjoint SKU sets can proceed independently. Test coverage uses independent PostgreSQL transactions from one application context. Verification through two running replicas is deferred.

**Alternatives.** A Java monitor coordinates threads in one process only. An unlocked read lets competing transactions plan from the same balance. A global inventory lock serializes unrelated SKUs. A Redis lease alone cannot enforce PostgreSQL counters, atomic ownership or rollback when a lease expires mid-write. The database already owns all participating rows and can enforce the complete transaction.

## Implemented schema

```mermaid
erDiagram
    sku ||--o{ inventory : stocks
    fulfilment_node ||--o{ inventory : holds
    inventory ||--o{ reservation_line : supplies
    reservation ||--|{ reservation_line : contains
    sku {
        bigint id PK
        text code UK
        text name
    }
    fulfilment_node {
        bigint id PK
        text code UK
        text name
        text type
    }
    inventory {
        bigint sku_id PK,FK
        bigint node_id PK,FK
        integer initial_quantity
        integer available_quantity
        integer reserved_quantity
        integer sold_quantity
        integer safety_stock
    }
    reservation {
        uuid id PK
        text status
        timestamptz created_at
        timestamptz expires_at
        timestamptz expired_at
    }
    idempotency_record {
        text operation_scope PK
        varchar idempotency_key PK
        bytea request_fingerprint
        text execution_status
        integer http_status
        bytea response_body
        text response_content_type
        text response_location
        timestamptz created_at
        timestamptz completed_at
    }
    reservation_line {
        uuid reservation_id PK,FK
        bigint sku_id PK,FK
        bigint node_id PK,FK
        integer quantity
    }
```

The service creates at least one line per successful header. PostgreSQL enforces the line-to-header reference and the composite line-to-position reference. The test-side checker independently reconciles each reserved counter to the sum of HELD quantities.

**Limitations** — Phase 1 capacity is the stock surplus at each SKU-node position. Future operational capacity limits and changes to safety stock while holds exist need review.

## Hybrid persistence

Flyway owns DDL. After migration, Hibernate validates its mappings. A single `JpaTransactionManager` receives the entity manager factory and the same pooled DataSource used by JdbcTemplate. Spring binds that connection to the transaction. Hibernate holds the connection so Spring can prepare the requested READ COMMITTED isolation. The test-only SKU mapping flushes an ORM insert before a JDBC insert referencing that SKU. The test forces rollback and checks both tables in a new transaction.

JDBC owns claims, row locks, stock movement, reservation inserts, expiry selection and transitions. The JPA repository exposes a single read-only fetch query. A lazily mapped, unidirectional one-to-many joins the two immutable entity types by reservation_id. Each line uses an embedded (reservation_id, sku_id, node_id) key. The fetch join retrieves the header, eligibility formula and ordered lines in one statement. A field-only response DTO carries the result to JSON. Each GET opens a fresh read transaction. Write paths never load the mutable database rows into a Hibernate persistence context. Open Session in View, the second-level cache and query cache are disabled.

## Synchronous reservation idempotency

The composite primary key is (operation_scope, idempotency_key). The assessment uses a global CREATE_RESERVATION scope, a case-sensitive key and permanent retention. Scope by authenticated caller in production. The key ledger grows with every distinct terminal attempt, including failures. Maintaining replay across a future schema or endpoint change requires retaining these bytes and compatible fingerprint semantics.

Normalize up to 100 raw lines with the Phase 1 checked aggregation. In ascending SKU order, encode each positive SKU as a big-endian signed 64-bit integer followed by its total quantity as a big-endian signed 32-bit integer. Fixed widths give each ordered cart one unambiguous byte sequence. Persist the 32-byte SHA-256 digest. JSON formatting, duplicate representation and input order do not affect identity.

One READ COMMITTED transaction inserts the claim using ON CONFLICT DO NOTHING. A unique-index conflict waits for the owner. If the owner rolls back, the waiter can insert. If the owner commits, a separate SELECT gets a fresh statement snapshot and reads its completed result. Equal digests replay the recorded HTTP status, bytea body, content type and optional Location. A different digest returns IDEMPOTENCY_KEY_CONFLICT and leaves the original record intact. A client timeout may hide a commit. Repeating the request resolves that ambiguity.

The owner verifies catalogue membership and prepares the entire plan under inventory row locks. Only UNKNOWN_SKU and OUT_OF_STOCK rejections from this planning step become terminal HTTP results. The owner otherwise transfers stock, inserts the header and ownership lines, serializes the creation DTO, and updates its sole IN_PROGRESS record to COMPLETED. Serialization, guarded updates and commit can all fail. Exceptions roll the claim and all business writes back together. The HTTP layer receives the result after commit. Malformed input and invalid keys fail before ownership. Transient infrastructure errors never become permanent business results.

A single short transaction is practical here because every effect is local to PostgreSQL. It also holds a connection and may block competing writers during a hot-key or hot-SKU wait. A payment provider cannot participate in that commit. Phase 3 needs durable checkout steps, external call identity and reconciliation of unknown outcomes before retry or compensation.

## Reservation ownership and expiration

The database stamps a new hold after inventory locking. V2 preserves V1 HELD rows, keeps the original positive lifetime constraint and permits exactly two state shapes. HELD has a null expired_at. EXPIRED has an expired_at at or after expires_at. A partial index on (expires_at, id) covers HELD candidates.

Each fixed-delay invocation processes at most 100 reservations by default. Every iteration calls a transactional processor on a separate Spring bean. Its single ordered selection takes one due HELD row FOR UPDATE SKIP LOCKED. PostgreSQL statement_timestamp() gives that selection one indexed cutoff. The processor then locks the inventory positions referenced by the immutable ownership lines, in ascending (sku_id, node_id) order. Each guarded transfer restores exactly the owned quantity at its original node and requires one affected row. A final guarded HELD-to-EXPIRED transition records PostgreSQL wall time. One commit releases both stock and ownership. Historical lines remain queryable. A failed release or transition rolls back the entire reservation. The scheduler logs the failure and ends the sweep. The next fixed delay bounds retries, though a repeatedly failing oldest reservation can delay later work and requires investigation.

All operations on an existing reservation acquire its header lock first, then affected inventory rows in canonical order. Creation locks stock first and inserts a new unique header. A future checkout claim must lock the existing reservation row and recheck HELD and database time under that lock. GET reports eligibility as `status = 'HELD' AND expires_at > statement_timestamp()` against the same statement snapshot as its lines. A due HELD row remains physically reserved and ineligible while waiting for release. Sweep backlog, locks and scheduler downtime can increase that lag.

## Verification boundary

Failsafe runs on disposable PostgreSQL 16.13 databases. The concurrency tests coordinate independent connections from one application context. The in-flight HTTP test holds a target inventory row, observes the winner waiting on that lock, then checks PostgreSQL's blocking graph for the duplicate waiting on the winner's key. Failure triggers observe actual stock writes before raising. Independent SQL reconciles every reserved counter against HELD ownership, checks conservation and safety stock, audits successful response references and line quantities, and rejects incomplete claims. HTTP tests check replayed bytes and headers. Hibernate statistics check that a fresh GET takes one prepared statement after a JDBC expiration. The scheduler test shortens the hold and observes release using SQL alone. Multi-process deployment and provider crash recovery belong to later evaluation.

## Checkout, uncertain payment and restart

The proposed Phase 3 checkout contract will claim a reservation, coordinate payment and record the order using a durable saga with short transactions. Review destination fields, authenticated ownership, checkout key scope and replay horizon, provider lookup semantics and recovery ownership before implementation.

1. Claim the reservation and save the saga step, amount, currency, payment intent, selected provider and stable provider charge key before any external call. Commit and release database locks.
2. Call the provider outside the transaction. The simulator should produce 15% declines and 5% unknown timeout outcomes on first logical charges. Repeated calls with the same key must refer to the same operation. A definitive decline releases stock once. A timeout persists an unresolved intent and schedules a status lookup. Retain stock while the result is unknown.
3. After confirmed payment, validate the final allocation and convert owned holds to sold units. Persist allocation, confirmed order, saga completion, replay response and corresponding outbox entries atomically. A transient failure retries this local step.
4. If fulfilment becomes permanently impossible after a confirmed charge, persist a compensating refund intent and stable, distinct refund key first. Reconcile ambiguous refunds using the same provider. Record completion and release remaining holds in a guarded transaction.

After kill -9, a survivor scans due nonterminal work, atomically claims a time-limited database lease and increments its ownership generation. Guard writes by generation and expected step so an old worker cannot finalize. A crash after sending a charge and before recording its reply looks identical to a lost request. Query the persisted provider and key, retry with the same key only under the provider's deduplication contract, and keep an unresolved result pending. Apply the same procedure to refunds. Never switch provider for an unresolved intent.

**Review** — Confirm provider lookup, deduplication retention and authoritative negative lookup semantics. If a provider cannot resolve an outcome within its retention window, surface it for operator reconciliation. Compare polling with signed provider callbacks plus a polling fallback.

## Allocation before and after payment

One selected origin node counts as one shipment. Total distance sums origin-to-destination distance once per selected node. Phase 1's node-order plan establishes feasibility only. The proposed Phase 4 optimizer compares feasible plans lexicographically by distinct shipping nodes, total distance, then the sorted (node ID, SKU ID, quantity) assignment. Future finalization must retain the feasible hold or transfer it atomically.

Seed the search with a quantity-aware greedy plan: repeatedly select the node covering the most remaining units within its capacity, breaking ties by distance and stable ID. A greedy dead end is inconclusive. Explore alternative node subsets and feasible quantity assignments with bounded branch-and-bound. Prune only when infeasibility or a valid lower bound rules out improvement. Use a deterministic state-expansion budget. On exhaustion, return the best feasible incumbent with a bound-reached flag and diagnostics. With no incumbent, report search exhaustion separately from proven infeasibility.

Before payment, reserve specific node quantities and capacity under the reservation ID. After payment the existing plan remains a feasible fallback under the fixed-capacity assumption. For a better plan, lock the union of nodes and inventory in canonical order. Spend only this reservation's existing holds plus newly validated free surplus. Transfer quantity and capacity deltas and finalize in a single transaction. A failed transfer rolls back all changes and preserves the original holds. Never spend another reservation's units.

**Review** — Confirm capacity lifetime, tie ordering and search budget. Benchmark small instances against exhaustive enumeration.

## Committed events and optional intelligence

Write each domain event to the PostgreSQL outbox in the same transaction as its business change. An asynchronous publisher retries until Kafka acknowledges, then marks delivery. Death between acknowledgement and marking can duplicate an event. Consumers should deduplicate by event ID in the same transaction as their local effects. Delivery is at least once. Review polling versus change-data capture and per-aggregate ordering requirements.

The deterministic allocation explanation API should return the chosen plan, constraints, objective values and search-bound outcome directly. Optional Spring AI tools may read allowlisted queries through a read-only database role with bounded inputs and outputs. Ground answers in returned record IDs and timestamps. Exclude mutation tools, arbitrary SQL, payment calls, safety-stock changes and order confirmation. The mandatory evaluation, reservation and checkout paths must run independently of Kafka and LLM availability.

**Review** — Which aggregates and operational records may be exposed, and what redaction is required?
