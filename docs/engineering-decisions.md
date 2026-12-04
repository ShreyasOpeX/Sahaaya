# Engineering decision worksheet

**Status** — proposals for review before Phase 1. The implemented foundation consists of one Spring Boot process, PostgreSQL and health probes. The scenarios below describe future behavior and acceptance tests.

## Deployment and ownership

Run one modular monolith as two stateless replicas behind a load balancer. Both use PostgreSQL as the authority for inventory, reservations, orders, idempotency records and checkout progress. Replica-local state cannot establish ownership. Introduce packages under `com.sahaaya` as behavior arrives: inventory, reservation, checkout, allocation, payment, idempotency, recovery, outbox, events, intelligence, observability, config and common. Keep feature-specific rules with their owning feature.

## Inventory under contention

For each (SKU, node), **initial = available + reserved + sold**. Available includes protected safety stock and means unreserved, unsold physical units. All counters must remain non-negative. Assume fixed initial inventory during an evaluation run. A new online hold of q positive units requires available − q ≥ safety stock. Record the hold's owner and quantity alongside the counter transfer in one transaction. Aggregate duplicate lines first. Reject the entire basket if any line fails.

| Choice for review | Benefit | Cost |
| --- | --- | --- |
| Lock affected rows with SELECT FOR UPDATE, validate, then write | Can inspect several balances and capacity together | More reads and time waiting on popular rows |
| Guard each atomic update with the availability predicate and require one affected row | Fewer database round trips for a predetermined plan | A late miss rolls back earlier line updates and may require replanning |

Propose the first approach for the initial multi-line implementation. Use the same acquisition order for every writer: claim the workflow/reservation first, lock affected capacity rows by node ID, then inventory rows by (SKU ID, node ID) ascending. Include both sides of any transfer. Keep candidate search outside the transaction and revalidate after locking. Disjoint baskets can proceed concurrently. Hot SKUs still serialize. Measure lock waits, deadlocks and aborted baskets before switching strategies.

**Review** — Is capacity a per-window unit budget or a limit on simultaneous shipments? Can replenishment or safety-stock increases occur while holds exist?

## Reservation ownership and expiration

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

Assume one shipment per origin node. Compare feasible plans lexicographically by distinct shipping nodes, total origin-to-destination distance (once per shipment), then the sorted (node ID, SKU ID, quantity) assignment. Enforce exact requested quantities, remaining node capacity and protected safety stock.

Seed the search with a quantity-aware greedy plan: repeatedly select the node covering the most remaining units within its capacity, breaking ties by distance and stable ID. A greedy dead end is inconclusive. Explore alternative node subsets and feasible quantity assignments with bounded branch-and-bound. Prune only when infeasibility or a valid lower bound rules out improvement. Use a deterministic state-expansion budget. On exhaustion, return the best feasible incumbent with a bound-reached flag and diagnostics. With no incumbent, report search exhaustion separately from proven infeasibility.

Before payment, reserve specific node quantities and capacity under the reservation ID. After payment the existing plan remains a feasible fallback under the fixed-capacity assumption. For a better plan, lock the union of nodes and inventory in canonical order. Spend only this reservation's existing holds plus newly validated free surplus. Transfer quantity and capacity deltas and finalize in a single transaction. A failed transfer rolls back all changes and preserves the original holds. Never spend another reservation's units.

**Review** — Confirm distance per shipment versus quantity-weighted distance, capacity lifetime, tie ordering and search budget. Benchmark small instances against exhaustive enumeration.

## Committed events and optional intelligence

Write each domain event to the PostgreSQL outbox in the same transaction as its business change. An asynchronous publisher retries until Kafka acknowledges, then marks delivery. Death between acknowledgement and marking can duplicate an event. Consumers should deduplicate by event ID in the same transaction as their local effects. Delivery is at least once. Review polling versus change-data capture and per-aggregate ordering requirements.

The deterministic allocation explanation API should return the chosen plan, constraints, objective values and search-bound outcome directly. Optional Spring AI tools may read allowlisted queries through a read-only database role with bounded inputs and outputs. Ground answers in returned record IDs and timestamps. Exclude mutation tools, arbitrary SQL, payment calls, safety-stock changes and order confirmation. The mandatory evaluation, reservation and checkout paths must run independently of Kafka and LLM availability.

**Review** — Which aggregates and operational records may be exposed, and what redaction is required?
