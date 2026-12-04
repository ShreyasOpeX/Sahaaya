# Engineering decision worksheet

**Status** — Phases 1 through 3 are implemented. Optimized allocation, multi-replica evaluation and event integrations remain proposals.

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

A single short transaction is practical here because every effect is local to PostgreSQL. It also holds a connection and may block competing writers during a hot-key or hot-SKU wait. A payment provider cannot participate in that commit. Phase 3 uses durable checkout steps, external call identity and reconciliation of unknown outcomes before retry or compensation.

## Reservation ownership and expiration

The database stamps a new hold after inventory locking. V2 preserves V1 HELD rows, keeps the original positive lifetime constraint and permits exactly two state shapes. HELD has a null expired_at. EXPIRED has an expired_at at or after expires_at. A partial index on (expires_at, id) covers HELD candidates.

Each fixed-delay invocation processes at most 100 reservations by default. Every iteration calls a transactional processor on a separate Spring bean. Its single ordered selection takes one due HELD row FOR UPDATE SKIP LOCKED. PostgreSQL statement_timestamp() gives that selection one indexed cutoff. The processor then locks the inventory positions referenced by the immutable ownership lines, in ascending (sku_id, node_id) order. Each guarded transfer restores exactly the owned quantity at its original node and requires one affected row. A final guarded HELD-to-EXPIRED transition records PostgreSQL wall time. One commit releases both stock and ownership. Historical lines remain queryable. A failed release or transition rolls back the entire reservation. The scheduler logs the failure and ends the sweep. The next fixed delay bounds retries, though a repeatedly failing oldest reservation can delay later work and requires investigation.

All operations on an existing reservation acquire its header lock first, then affected inventory rows in canonical order. Creation locks stock first and inserts a new unique header. Checkout locks the existing reservation row and rechecks HELD and database time under that lock. GET reports eligibility as `status = 'HELD' AND expires_at > statement_timestamp()` against the same statement snapshot as its lines. A due HELD row remains physically reserved and ineligible while waiting for release. Sweep backlog, locks and scheduler downtime can increase that lag.

## Verification boundary

Failsafe runs on disposable PostgreSQL 16.13 databases. The concurrency tests coordinate independent connections from one application context. The in-flight HTTP test holds a target inventory row, observes the winner waiting on that lock, then checks PostgreSQL's blocking graph for the duplicate waiting on the winner's key. Failure triggers observe actual stock writes before raising. Independent SQL reconciles every reserved counter against HELD ownership, checks conservation and safety stock, audits successful response references and line quantities, and rejects incomplete claims. HTTP tests check replayed bytes and headers. Hibernate statistics check that a fresh GET takes one prepared statement after a JDBC expiration. The scheduler test shortens the hold and observes release using SQL alone. Multi-process deployment and provider crash recovery belong to later evaluation.

## Checkout, uncertain payment and restart

An order and its saga share a UUID. The order owns the immutable reservation ID, destination, amount and currency. The saga owns the frozen price map, provider keys, receipts, retry schedule and lease. PostgreSQL derives payment status from the saga state. A unique reservation reference prevents two checkout owners. A composite foreign key requires the saga and order to identify the same reservation. An in-progress checkout key references a saga through a deferred foreign key. The transaction can therefore claim the key first and must establish its durable owner before commit. Early business rejections complete the key without creating an order.

```mermaid
erDiagram
    reservation ||--o| customer_order : produces
    customer_order ||--|| checkout_saga : progresses
    customer_order ||--o{ order_line : confirms
    inventory ||--o{ order_line : supplies
    checkout_saga o|--|| idempotency_record : resumes
```

```mermaid
stateDiagram-v2
    [*] --> PAYMENT_PENDING
    PAYMENT_PENDING --> PAYMENT_UNKNOWN
    PAYMENT_UNKNOWN --> PAYMENT_UNKNOWN
    PAYMENT_PENDING --> PAYMENT_DECLINED
    PAYMENT_UNKNOWN --> PAYMENT_DECLINED
    PAYMENT_PENDING --> PAYMENT_PAID
    PAYMENT_UNKNOWN --> PAYMENT_PAID
    PAYMENT_PAID --> CONFIRMED
    PAYMENT_PAID --> REFUND_PENDING
    REFUND_PENDING --> REFUND_UNKNOWN
    REFUND_UNKNOWN --> REFUND_UNKNOWN
    REFUND_PENDING --> COMPENSATED
    REFUND_UNKNOWN --> COMPENSATED
```

| Transaction | Locks and durable effect |
| --- | --- |
| Acquire | Claim CHECKOUT key, lock reservation header, check HELD and database wall time after the lock wait. Snapshot server prices and destination. Guard the deadline again on transition to CHECKOUT_IN_PROGRESS. Insert the new PENDING order and saga with two random UUID operation keys. Commit before calling the provider. |
| Claim work | Select one due nonterminal saga ordered by next attempt and ID with FOR UPDATE SKIP LOCKED. Set lease owner, database deadline and increment the fence. Commit. |
| External operation | The worker performs a bounded HTTP call using the persisted intent. It holds no PostgreSQL transaction during the call. |
| Record paid or unknown | Lock the saga under expected state, owner, fence and unexpired lease. Store the receipt or the classified retry, release the lease and schedule the next step. |
| Confirm, decline or compensate | Lock idempotency record, saga, reservation, order, then inventory in ascending SKU and node order. Sell or release the recorded quantities. Guard every transfer and terminal update. Persist the original response bytes and ownership transitions together. |
| Retry | A technical failure rolls back the result transaction. A separate fenced write records a retry. Integrity errors retain ownership with INTEGRITY_REVIEW. A terminal fulfilment rejection from the allocation boundary commits REFUND_PENDING before initiating any refund. |

New orders insert new rows during acquisition. All paths touching existing business rows follow the hierarchy above. Single-row lease and expiry transactions acquire only the locks they need. A duplicate request reads the existing key after the unique-index wait and polls committed snapshots outside the creation transaction. Checkout eligibility ends when the reservation leaves HELD. Ordinary expiration selects only HELD rows. Decline and completed refund move checkout ownership to RELEASED. Confirmation moves it to CONFIRMED and writes exact historical order lines. Shipment count is the distinct number of provisional nodes.

| Interruption | Durable recovery |
| --- | --- |
| After intent, before charge | Reclaim PAYMENT_PENDING and POST the stored charge key. |
| During the call or after provider commit, before recording the result | Reclaim the lease and reuse the same key. PAYMENT_UNKNOWN first looks up the charge. A missing key permits another identical POST. |
| After recording successful payment | PAYMENT_PAID resumes local confirmation. |
| During confirmation | The failed transaction leaves stock, lines and response at their prior committed values. Reclaim PAYMENT_PAID. |
| During refund or before saving its receipt | REFUND_PENDING reuses the stable refund key. REFUND_UNKNOWN queries it and can safely resubmit. Only a definitive REFUNDED receipt permits release. |
| After terminal commit, before HTTP delivery | The original key returns the saved bytes and headers. |

One worker processes up to eight steps per sweep. The default fixed delay is 100 ms, lease 15 seconds, connection timeout 500 ms and response timeout 800 ms. Unknown outcomes and technical failures back off from 250 ms to 30 seconds. A stalled worker can resume only while its fence, owner, state and lease remain valid. Exhausting client patience or passing the reservation deadline preserves unresolved ownership. Operator investigation may be needed for a persistent provider conflict or damaged ownership record. The shared scheduler can delay ordinary expiry while a checkout sweep is busy.

The mock provider serializes writes using SQLite BEGIN IMMEDIATE. A primary key on operation kind and key preserves the original result. A unique original charge key limits each successful charge to one full refund, even with competing refund keys. Conflicting financial parameters return 409. A 404 lookup means the key has no committed record at that instant. SQLite busy/unavailable replies are unresolved. Durable retention and identical-request replay are required provider guarantees. Process restart tests use the original storage. Phase 5 will test recovery across deployed application replicas.

## Quantity-aware allocation

After payment, the worker reads all positions for the held SKUs in one PostgreSQL statement. Each position contributes unprotected available units plus this reservation's original hold. V4 stores decimal node coordinates at microdegree precision. Existing rows default to the synthetic origin (0,0) until provisioned. Distances are Haversine distances with Earth radius 6,371,000 m, rounded once per node.

The allocator tries each node in ascending distance and ID order. If no individual node can fill the cart, it seeds a feasible incumbent from both provisional ownership and deterministic nearest-node-per-SKU greedy allocation. Branch-and-bound tests remaining aggregate capacity and prunes supersets exceeding the incumbent shipment count. At equal count it can prune greater distance. Minimal feasible subsets use every member. Redundant subsets have smaller representatives. There is no node dominance filter. Sorted node IDs resolve objective ties and assignment fills nearest nodes first. Worst-case unrestricted search is exponential. Each expanded state can scan and sort the candidate positions. The default budget is 2,000 expansions, configurable via `sahaaya.allocation.budget`. A bounded search returns the best feasible incumbent found.

Planning holds no inventory locks. Confirmation checks the saga fence and locks the header, order and union of original and proposed positions in ascending SKU/node order. It verifies exact demand, frozen prices, ownership and current surplus. A capacity race selects original ownership for the entire cart. One guarded update per position implements available + old - new, reserved - old and sold + new. Historical reservation lines retain the provisional quantities. Confirmed order lines describe the sale. The response and JSON decision snapshot commit in the same transaction.

GET /orders/{id}/allocation/explanation returns the committed plan, compared greedy and provisional alternatives, distances, quantities, safety floors and locked balances. Unknown orders return 404. Pending, declined and legacy orders without recorded decisions return 409. Optimality refers to the planning snapshot. Snapshot metrics are estimates of geographic distance, not route lengths.

Run the benchmark from the repository root after compiling the module with Java 21:

```sh
java --class-path inventory-service/target/classes harness/allocation-benchmark/Benchmark.java
```

## Committed events and optional intelligence

Write each domain event to the PostgreSQL outbox in the same transaction as its business change. An asynchronous publisher retries until Kafka acknowledges, then marks delivery. Death between acknowledgement and marking can duplicate an event. Consumers should deduplicate by event ID in the same transaction as their local effects. Delivery is at least once. Review polling versus change-data capture and per-aggregate ordering requirements.

The deterministic allocation explanation API should return the chosen plan, constraints, objective values and search-bound outcome directly. Optional Spring AI tools may read allowlisted queries through a read-only database role with bounded inputs and outputs. Ground answers in returned record IDs and timestamps. Exclude mutation tools, arbitrary SQL, payment calls, safety-stock changes and order confirmation. The mandatory evaluation, reservation and checkout paths must run independently of Kafka and LLM availability.

**Review** — Which aggregates and operational records may be exposed, and what redaction is required?
