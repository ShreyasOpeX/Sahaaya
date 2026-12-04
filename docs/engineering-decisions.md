# Engineering decision worksheet

**Status** — Phase 1 inventory decisions are implemented. Later lifecycle, checkout and integration sections remain proposals for review.

## Deployment and ownership

Run one modular monolith as two stateless replicas behind a load balancer. Both use PostgreSQL as the authority for inventory, reservations, orders, idempotency records and checkout progress. Replica-local state cannot establish ownership. Introduce packages under `com.sahaaya` as behavior arrives: inventory, reservation, checkout, allocation, payment, idempotency, recovery, outbox, events, intelligence, observability, config and common. Keep feature-specific rules with their owning feature.

## Inventory under contention

For each (SKU, node), **initial = available + reserved + sold**. Available includes protected safety stock and means unreserved, unsold physical units. All counters must remain non-negative. Assume fixed initial inventory during an evaluation run. A new online hold of q positive units requires available − q ≥ safety stock. Record the hold's owner and quantity alongside the counter transfer in one transaction. Aggregate duplicate lines first. Reject the entire basket if any line fails.

| Choice for review | Benefit | Cost |
| --- | --- | --- |
| Lock affected rows with SELECT FOR UPDATE, validate, then write | Can inspect several balances and capacity together | More reads and time waiting on popular rows |
| Guard each atomic update with the availability predicate and require one affected row | Fewer database round trips for a predetermined plan | A late miss rolls back earlier line updates and may require replanning |

**Implemented choice.** Use PostgreSQL READ COMMITTED and lock every candidate inventory row with `ORDER BY i.sku_id, i.node_id FOR UPDATE OF i`. SKU IDs, node IDs and the membership of the candidate set are stable during reservation processing. Warehouse and store rows, the SKU catalogue and inventory positions are provisioned in advance. Replenishment, physical-store sales and catalogue mutation are outside this phase. The query waits for conflicting writers, reads their committed balances after the wait, and holds all locks through commit. With fixed keys there are no newly eligible rows to discover or acquire out of order. Every reserving transaction sees an authoritative balance for each row it may update. A later feature that creates candidate rows during reservation processing must revisit this argument.

Normalize before entering a Spring-managed transaction. Reject missing or empty carts, more than 100 raw lines, invalid IDs and non-positive quantities. A normalized SKU request and each stored quantity fit a signed 32-bit integer (0 through 2,147,483,647 for counters, 1 through 2,147,483,647 for requests and holds). Java checks duplicate additions with `Math.addExact`. The SQL conservation check widens the first addend to bigint. A guarded transfer cannot overflow the reserved counter because reserved plus the transferable quantity is at most the initial quantity.

Check catalogue membership inside the transaction. A known SKU without inventory has insufficient stock. Plan from the locked positions in ascending SKU and node order. At each node take the lesser of unmet demand and available minus safety stock. Reject any remaining demand before writing. Update the selected rows with a positive-quantity and surplus predicate, require one changed row per transfer, then insert the HELD header and exact ownership lines. One database wall-clock sample after locking and transfers sets creation and the five-minute deadline. Transaction start time would shorten the hold after a lock wait. Domain failures and database failures propagate through the transaction boundary and roll back all writes.

For L input lines, S distinct SKUs and R candidate rows, normalization costs O(L log S). The Java pass over locked rows costs O(R log S) with the ordered demand map. The query may also sort R rows. The service materializes O(S + R) data and issues one guarded update per selected position. Hot SKUs serialize even when different nodes could supply two baskets. Disjoint SKU sets can proceed independently. Test coverage uses independent PostgreSQL transactions from one application context. Verification through two running replicas is deferred.

**Alternatives.** A Java monitor coordinates threads in one process only. An unlocked read lets competing transactions plan from the same balance. A global inventory lock serializes unrelated SKUs. A Redis lease alone cannot enforce PostgreSQL counters, atomic ownership or rollback when a lease expires mid-write. The database already owns all participating rows and can enforce the complete transaction.

## Phase 1 schema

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

## Reservation ownership and expiration

Phase 1 stores the deadline but has no expiry worker or public write API. Repeating the internal service call can create a second reservation. Phase 2 review should settle key scope and retention, the in-flight replay contract, expiry sweep frequency, batch size, and how clients observe a hold between its deadline and physical release.

POST /reservations creates a five-minute hold using a PostgreSQL deadline. A periodic worker on either replica claims due active reservations in small batches, skipping locked candidates. Under the reservation row lock, check state and database wall time again. For an active hold at or beyond its deadline, mark expired and return its reserved units to available atomically. For checkout, require active and strictly before deadline at claim time, then transition to checking out. Exactly one transition wins. Ordinary expiration only owns active carts. Payment reconciliation retains its holds until a definitive outcome or explicit compensation.

**Review** — Agree on expiry sweep lag and the escalation time for a prolonged unknown payment. An inline deadline check protects checkout even between sweeps.

## Checkout, uncertain payment and restart

POST /checkout confirms reservation ownership, charges payment, finalizes fulfilment allocation, then confirms the order. Propose a durable saga with short transactions.

1. Claim the reservation and save the saga step, amount, currency, payment intent, selected provider and stable provider charge key before any external call. Commit and release database locks.
2. Call the provider outside the transaction. The simulator should produce 15% declines and 5% unknown timeout outcomes on first logical charges. Repeated calls with the same key must refer to the same operation. A definitive decline releases stock once. A timeout persists an unresolved intent and schedules a status lookup. Retain stock while the result is unknown.
3. After confirmed payment, validate the final allocation and convert owned holds to sold units. Persist allocation, confirmed order, saga completion, replay response and corresponding outbox entries atomically. A transient failure retries this local step.
4. If fulfilment becomes permanently impossible after a confirmed charge, persist a compensating refund intent and stable, distinct refund key first. Reconcile ambiguous refunds using the same provider. Record completion and release remaining holds in a guarded transaction.

After kill -9, a survivor scans due nonterminal work, atomically claims a time-limited database lease and increments its ownership generation. Guard writes by generation and expected step so an old worker cannot finalize. A crash after sending a charge and before recording its reply looks identical to a lost request. Query the persisted provider and key, retry with the same key only under the provider's deduplication contract, and keep an unresolved result pending. Apply the same procedure to refunds. Never switch provider for an unresolved intent.

**Review** — Confirm provider lookup, deduplication retention and authoritative negative lookup semantics. If a provider cannot resolve an outcome within its retention window, surface it for operator reconciliation. Compare polling with signed provider callbacks plus a polling fallback.

## Write idempotency

Require an Idempotency-Key on every business write. Propose a unique key scoped to client and operation. Fingerprint the validated canonical payload and relevant path parameters with SHA-256. Specify normalization for numeric fields, omitted defaults and line ordering. Reject reuse with a different fingerprint as a conflict.

Create the record transactionally with the mutation or saga start. Database uniqueness arbitrates concurrent submissions. A matching terminal record returns its original HTTP status, content type and body, including recorded business failures. For matching in-flight requests, briefly wait or return a retryable in-progress conflict with the same operation ID and Retry-After. Do not mark that interim response terminal. Commit the terminal response alongside the final business transition. Recovery resumes the linked saga, including provider lookup, before publishing a final result.

**Review** — Set the client retry horizon and retention for terminal keys. Keep unresolved keys for the lifetime of the operation. Decide whether duplicate basket lines are equivalent for fingerprinting.

## Allocation before and after payment

One selected origin node counts as one shipment. Total distance sums origin-to-destination distance once per selected node. Phase 1's node-order plan establishes feasibility only. The proposed Phase 4 optimizer compares feasible plans lexicographically by distinct shipping nodes, total distance, then the sorted (node ID, SKU ID, quantity) assignment. Future finalization must retain the feasible hold or transfer it atomically.

Seed the search with a quantity-aware greedy plan: repeatedly select the node covering the most remaining units within its capacity, breaking ties by distance and stable ID. A greedy dead end is inconclusive. Explore alternative node subsets and feasible quantity assignments with bounded branch-and-bound. Prune only when infeasibility or a valid lower bound rules out improvement. Use a deterministic state-expansion budget. On exhaustion, return the best feasible incumbent with a bound-reached flag and diagnostics. With no incumbent, report search exhaustion separately from proven infeasibility.

Before payment, reserve specific node quantities and capacity under the reservation ID. After payment the existing plan remains a feasible fallback under the fixed-capacity assumption. For a better plan, lock the union of nodes and inventory in canonical order. Spend only this reservation's existing holds plus newly validated free surplus. Transfer quantity and capacity deltas and finalize in a single transaction. A failed transfer rolls back all changes and preserves the original holds. Never spend another reservation's units.

**Review** — Confirm capacity lifetime, tie ordering and search budget. Benchmark small instances against exhaustive enumeration.

## Committed events and optional intelligence

Write each domain event to the PostgreSQL outbox in the same transaction as its business change. An asynchronous publisher retries until Kafka acknowledges, then marks delivery. Death between acknowledgement and marking can duplicate an event. Consumers should deduplicate by event ID in the same transaction as their local effects. Delivery is at least once. Review polling versus change-data capture and per-aggregate ordering requirements.

The deterministic allocation explanation API should return the chosen plan, constraints, objective values and search-bound outcome directly. Optional Spring AI tools may read allowlisted queries through a read-only database role with bounded inputs and outputs. Ground answers in returned record IDs and timestamps. Exclude mutation tools, arbitrary SQL, payment calls, safety-stock changes and order confirmation. The mandatory evaluation, reservation and checkout paths must run independently of Kafka and LLM availability.

**Review** — Which aggregates and operational records may be exposed, and what redaction is required?
