# Design document outline for developer review

Use these verified implementation facts to select the material for the personal one-to-two-page submission. The component and relationship diagrams in the README can be reused. The older design worksheet contains estimates and historical configuration.

| Topic | Facts to cover |
|---|---|
| Deployment | NGINX routes to two identical Spring Boot replicas. Each reaches shared PostgreSQL and an independent HTTP provider with SQLite receipts. |
| Data and ownership | One inventory row per SKU/node. Reservation lines record the original hold. Order lines record the final sale. One order and saga per reservation. A saga holds immutable provider keys. |
| Consistency | Under READ COMMITTED, guarded SQL transfers stock and checks affected-row counts. The database enforces the safety floor and stock balance. A shared JpaTransactionManager covers JDBC writes and JPA reads. |
| Lock order | Terminal checkout locks the idempotency record, fenced saga, existing reservation, order, then inventory in ascending SKU/node order. Expiry locks one due HELD reservation with SKIP LOCKED before locking its positions. |
| Transaction boundaries | Reservation and replay bytes commit together. Checkout ownership, order and intent commit before calling the provider. Workers commit a lease, call over HTTP, then conditionally persist the outcome. Order lines, stock sale, explanation and terminal reply share a final transaction. |
| Failure modes | A decline releases the original hold. A timeout preserves ownership and starts reconciliation. A terminal post-payment rejection requires a successful refund before releasing stock. A technical database failure rolls back and is retried. |
| Recovery | Work selection uses database time, expiring leases and a fencing version. A stale result cannot supersede a newer claim. Provider uniqueness protects repeat charge and refund calls. |
| Allocation | Minimize shipment count, then sum of per-node distances, then deterministic identifiers. Capacity includes free stock above safety stock plus the order's own hold. Single-node checks and bounded branch-and-bound improve a feasible incumbent. Search can be exponential. Locked revalidation can restore the provisional plan. |
| Boundaries | Synthetic INR pricing, geographic distance and simulated payments. Shared database and provider are single failure domains. Authorization, Kafka and AI are outside the evaluated scope. |
| Evidence | Use the release report for the full-run counts, the kill-to-checkpoint interval, wire concurrency, exact replays and the independent receipt reconciliation. Cite the burst separately from the two-wave workload. |

The developer chooses the rationale, trade-offs and final wording and reviews the exported document before packaging.
