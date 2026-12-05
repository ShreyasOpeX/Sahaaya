# Sahaaya — release verification report

Evidence reviewed from the private repository after the final evaluation. This is an assessment deployment, not a production certification. The final Java build was reported as 52 passing integration tests by the local developer agent; this review did not rerun Docker or Maven.

## Requirement status

| Requirement | Status | Evidence and qualification |
|---|---|---|
| Five warehouses, 200 stores, 50 SKUs, approximately 1,200 units | PASS | 205 registered nodes; 130 stocked nodes; 347 inventory positions; 1,200 physical, 25 protected, 1,175 reservable. |
| Atomic reservation, expiry, safety-stock constraints | PASS | Reported integration suite and independent final-state checks in the two-wave workload. Five-minute TTL retained. |
| Payment decline and unknown outcome handling | PASS | Two-wave run: 123 declines, 31 ambiguous sagas observed, 583 confirmed. All final payment checks zero. |
| 5,000 logical purchase workflows | PASS | Two-wave run completed 5,000 at 200 peak outstanding HTTP requests, 2,878 checkout calls including retries. |
| 5,000 concurrent checkout requests | PASS | Dedicated contention experiment reached 5,000 requests with headers sent and responses outstanding, against 50 distinct real reservations. Combined run launched 5,000 checkout tasks against 1,175 holds; measured wire peak was 4,967. |
| Actual replica termination during combined workload | PASS | Both upstream IPs observed; replica 1 terminated with 1,097 nonterminal sagas; all 1,097 retained charge keys, advanced fences, and reached terminal states before restart. |
| Six-minute post-kill inventory checkpoint | PASS | Combined run's separate database checkpoint at 360.584705 seconds: reserved 0, imbalances 0, floor violations 0. Earlier runner snapshot at 359.792349 seconds is not used as the six-minute proof. |
| 500 random original-key replays | PASS | Combined run: 500/500 checkout replies equal in status, raw body and relevant headers, before/after effects unchanged. Two-wave run independently matched 500/500. |
| Independent inventory/payment reconciliation | PASS | Two-wave and dedicated contention tests have persisted zero-violation reports. |
| Independent full combined-run reconciliation | UNVERIFIED | Combined results and checkpoint exist, but its final independent invariants.json was not committed. Recover it from the preserved Compose project; do not substitute another run's report. |
| Allocation beats nearest-node greedy | PASS | 240 vs 137 split orders out of 254; 42.92% relative reduction; total shipments 650 vs 398; 2 bounded searches; zero feasibility failures reported. |
| Allocation explanation API | PASS | Reported functional API and integration verification. |
| Two-replica deployment, Swagger UI | PASS | Reported local Compose and Swagger checks; fresh local health check recommended before submission. |
| Personally reasoned 1–2 page design and extracted ZIP run | UNVERIFIED | Candidate must finalize and verify locally. |

## Actual experiments (keep separate)

| Metric | Initial workflow run | Repeat two-wave run | Dedicated contention | Combined checkout burst |
|---|---:|---:|---:|---:|
| Logical requests/workflows | 5,000 | 5,000 | 5,000 | 5,000 |
| Distinct real reservations | 727 | 706 | 50 | 1,175 |
| Peak requests with headers sent awaiting response | Not recorded | 200 | 5,000 | 4,967 |
| Peak client checkout requests | 200 | 200 | — | 5,000 |
| Checkout HTTP calls incl. retries | 4,172 | 2,878 | 5,050 | 12,742 |
| Confirmed client outcomes | 608 | 583 | 44 | 961 |
| Definitive declines | 117 | 123 | 6 | 214 |
| Reservation out of stock | 4,273 | 4,294 | — | — |
| Checkout ownership conflicts | — | — | 4,950 | 3,825 |
| Exhausted client retries | 2 | 0 | 0 reported | 0 reported |
| Workload seconds | 82.39 | 52.70 | 21.84 | 119.72 |
| Final available / reserved / sold | 32 / 0 / 1,168 | 91 / 0 / 1,109 | 1,156 / 0 / 44 | 239 / 0 / 961 |
| Replay matches | 500/500 | 500/500 | Not run | 500/500 |
| Independent final violations | 0 | 0 | 0 | Missing report |

The initial run's durable records contain 610 confirmed orders and 117 declines; the two exhausted clients therefore did not imply leaked business state. Their individual response delivery was not established. The repeat run has no reported exhausted clients. HTTP 502 and 503 responses during chaos are transient and retried using the original key; they are not hidden in the terminal counts. Combined run recorded 626 HTTP 502 and 7,116 HTTP 503 responses. It observed 60 ambiguous sagas. Workload P50/P95/P99 latency was 17.61/109.407/114 seconds. Including checkpoint and replay the combined run took 389.047 seconds. Client concurrency measures outstanding tasks or transmitted requests, not simultaneous database transactions.

## Evidence

- [Initial run](evaluation/05a0e673e19c44e3b59be50c2aaf249a/results.json), [independent checks](evaluation/05a0e673e19c44e3b59be50c2aaf249a/invariants.json)
- [Repeat two-wave run](evaluation/ffec8f31c5824a719cde005e38cf1a38/results.json), [independent checks](evaluation/ffec8f31c5824a719cde005e38cf1a38/invariants.json), [replays](evaluation/ffec8f31c5824a719cde005e38cf1a38/replay.json)
- [Dedicated contention](evaluation/checkout-burst.json)
- [Combined run](evaluation/28c480db31584d7ab4a310d2920e4270/results.json), [six-minute checkpoint](evaluation/28c480db31584d7ab4a310d2920e4270/checkpoint.json), [replays](evaluation/28c480db31584d7ab4a310d2920e4270/replay.json)
- [Evidence manifest](evaluation/release-verification.json)

The final combined-run receipt reconciliation is an evidence gap, not a confirmed application failure. Recover the independent report using the preserved local project (see submission instructions). Do not regenerate data, delete volumes, or rewrite measured results. The exact 5,000 wire peak was observed in the dedicated experiment, not the combined run.

## Scope and trade-offs

Bounded allocation may return a feasible incumbent without proving optimality. The 254-case benchmark uses a separate generated allocation set; it is not the split rate of the one-unit checkout burst. PostgreSQL, NGINX and the provider remain single failure domains. The mock provider, local loopback deployment, operation-wide idempotency scope and absence of authentication are intentional assessment limits. Kafka and Spring AI are not implemented. The explanation endpoint is implemented; no measured hot-SKU sharding gain is claimed. The private repository retains genuine commit history; do not alter timestamps to fill commit gaps.

See [README](../README.md), [engineering decisions](engineering-decisions.md), [design outline](design-outline.md) and [submission instructions](submission.md).
