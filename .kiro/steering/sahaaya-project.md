# Sahaaya project steering

**Repository takeover.** This is a partially completed assessment project. Do not restart implementation, replace existing architecture or rewrite working components unnecessarily.

**Project identity:** AI-assisted, event-driven omnichannel inventory reservation and intelligent fulfilment engine for retail flash-sale inventory management. Aptos SDE internship assessment, Problem 1. Deadline December 5, 2026, 10 AM IST.

**Workspace:** `C:\Users\shrey\Sahaaya`  
**Branch:** `feature/distributed-fulfilment`  
**Baseline:** Phase 3 commit `512238a` verified and merged.

## Technology stack (preserve)

- Java 21
- Spring Boot 3.5.16
- Maven 3.9.12
- PostgreSQL 16.13
- Flyway for migrations
- Spring Data JPA + Hibernate ORM
- Spring JDBC + JdbcTemplate
- Shared `JpaTransactionManager`
- JUnit 5 + Testcontainers
- Docker Compose
- Spring Boot Actuator

**Additional planned:** NGINX, Apache Kafka (KRaft), transactional outbox, Spring AI, Springdoc OpenAPI, independent load-testing harness.

Do not introduce alternative technologies or major dependency upgrades without concrete requirement.

## Completed and verified baseline

**Phase 0:** Application foundation.

**Phase 1:** Transactional inventory consistency.

**Phase 2 (35 passing tests):**
- Atomic multi-SKU reservations
- PostgreSQL row-level locking
- Distributed idempotency with exact HTTP response replay
- Automatic five-minute reservation expiry
- Distributed-safe expiry workers
- Shared JPA/JDBC transaction management

**Phase 3 (49 passing tests):**
- Durable checkout Saga
- Independent HTTP payment provider
- Payment success, decline and ambiguous timeout handling
- Durable payment reconciliation
- Refund compensation
- Checkout idempotency
- Worker leases and fencing
- Recoverable external payment operations
- JPA-based order retrieval

**Phase 4 (interrupted, partially implemented):**
- V4 migration with node coordinates
- `Allocator.java` with branch-and-bound optimization
- `AllocationService.java` with atomic reallocation
- Allocation benchmark harness
- Some uncommitted changes to checkout/saga

## Non-negotiable business invariants

For every SKU and fulfilment node:
```
initial_quantity = available_quantity + reserved_quantity + sold_quantity
available_quantity >= safety_stock
```

All counters remain non-negative.

**Transactional guarantees:**
- No overselling
- Every reservation has exact durable inventory ownership
- Every successful order has successful non-refunded payment
- One reservation produces at most one logical order
- One checkout produces at most one effective charge
- Compensation produces at most one effective refund
- Unknown payments retain stock until definitive reconciliation
- Expiry cannot release inventory owned by active checkout
- Every terminal HTTP response corresponds to committed durable state
- All business writes support durable idempotency

**PostgreSQL is authoritative.** Never rely on JVM-local locks for distributed correctness. Never hold inventory row locks during external payment calls. Do not use Kafka or LLM to determine transactional inventory correctness.

## Transaction boundaries and lock order

**Reservation creation:**
1. Claim idempotency key (unique insert or wait)
2. Lock inventory rows: `ORDER BY sku_id, node_id FOR UPDATE`
3. Validate capacity, transfer stock
4. Insert reservation header and lines
5. Complete idempotency record
6. Commit together

**Checkout acquisition:**
1. Claim CHECKOUT idempotency key
2. Lock reservation header `FOR UPDATE`
3. Check HELD status and PostgreSQL wall time
4. Snapshot prices and destination
5. Insert order and saga with provider keys
6. Commit before external call

**Saga confirmation (terminal):**
1. Lock idempotency record
2. Lock saga (validate state, owner, fence, lease)
3. Lock reservation
4. Lock order
5. Lock inventory in ascending `sku_id, node_id` order
6. Execute all guarded transfers atomically
7. Persist allocation decision JSON
8. Complete idempotency record
9. Commit together

**All operations on existing reservations:** Lock reservation header first, then inventory rows in canonical order.

## Hybrid persistence model

- **Flyway** owns DDL
- **JDBC** owns: claims, row locks, stock movement, reservation/order/saga inserts, expiry, state transitions
- **JPA** owns: read-only fetch queries for reservations and orders
- Single `JpaTransactionManager` binds both JDBC and ORM to same connection
- Write paths never load mutable rows into Hibernate persistence context
- Open Session in View, second-level cache and query cache are disabled

## Git restrictions (developer manages all Git mutations)

**You must never:**
- Create or switch branches
- Stage files (`git add`)
- Commit
- Push, pull, rebase, stash
- Create pull requests or merge branches
- Rewrite history

**You may only:**
- Read repository state (`git status`, `git log`, `git diff`, `git show`)
- Run `git diff --check` for whitespace validation

**At milestones:** Provide exact file groups and suggested Conventional Commit messages for the developer to execute manually.

## Testing requirements

**Preserve all 49 existing passing integration tests.** Do not disable tests to achieve successful build.

**Run after every code change:**
```powershell
.\mvnw.cmd -B -ntp clean verify
```

**Verification requirements:**
- Build must compile both production and test sources for Java 21
- All integration tests must pass with zero failures, zero errors, zero skips
- Run actual Docker Compose deployment: `docker compose up --build -d --wait`
- Verify health endpoints return HTTP 200 UP
- Check Flyway migrations applied successfully
- Do not remove persistent database volumes to hide migration problems
- Do not start concurrent Maven builds

**Test coverage must demonstrate:**
- Concurrency: Multiple competing transactions, hot SKUs, duplicate keys
- Rollback safety: Triggered failures, integrity checks
- Idempotency: Exact response replay for same keys
- Worker fencing: Lease expiry, competing processors
- Crash recovery: Actual SIGKILL during workflows
- Inventory conservation: SQL reconciliation of all counters

## Phase boundaries and priorities

**Current work: Complete Phase 4**

Priority order:
1. **Allocation verification** - Verify existing `Allocator.java` and `AllocationService.java` work correctly
2. **Atomic stock correctness** - Ensure allocation finalization preserves invariants under concurrency
3. **Two-replica deployment** - Complete Docker Compose with NGINX, two app replicas
4. **Actual crash recovery** - Reproducible SIGKILL recovery verification
5. **Mandatory evaluation harness** - 5,000 concurrent checkouts, invariant checker
6. **Swagger UI** - Springdoc OpenAPI integration
7. **Submission documentation** - README, architecture diagram, design worksheet

**Optional (only if time permits):**
- Kafka with transactional outbox
- Spring AI read-only copilot

**Stop at Phase 4 boundary** for developer review and manual merge. Do not begin Phase 5 until explicitly requested.

## Verification commands

If `JAVA_HOME` needs configuration:
```powershell
$env:JAVA_HOME='C:\Program Files\Java\jdk-21'
```

Required checks:
```powershell
.\mvnw.cmd -B -ntp clean verify
docker compose config --quiet
docker compose up --build -d --wait
git diff --check
```

## Implementation guidelines

**Avoid:**
- Repeated repository-wide scans
- Rewriting existing functioning code
- Generating enormous planning documents
- Excessive explanations during implementation
- Premature framework abstractions
- Repeating already completed tests
- Spending time on optional enhancements before mandatory functionality

**When changes are needed:**
- Read existing code first
- Preserve unrelated developer changes
- Match existing code style and patterns
- Keep commits atomic and well-scoped

**Reporting:**
- Never claim an unexecuted test passed
- Do not fabricate commit history or test results
- Report actual execution results with evidence
- Distinguish attempted workflows from actual HTTP requests
- Report configured and achieved concurrency honestly

## Assessment constraints

- Keep repository private
- Do not upload assessment material to external services
- All code and documentation in English
- Submission format: `FullName_P1.zip`
- Exclude: credentials, build artifacts, database volumes, downloaded models, assessment PDFs, caches

## Current Phase 4 status

**Already implemented:**
- V4 migration with `latitude`/`longitude` on `fulfilment_node`
- `allocation_decision jsonb` column on `customer_order`
- `Allocator.java` with branch-and-bound optimization
- `AllocationService.java` with allocation finalization
- `ExplanationController.java` for allocation explanations
- Benchmark harness in `harness/allocation-benchmark/Benchmark.java`

**Uncommitted changes exist in:**
- `README.md`
- `docs/engineering-decisions.md`
- `CheckoutProcessor.java`
- `OwnedStock.java`
- `SagaTransitions.java`
- `CheckoutIT.java`
- `InventoryInvariants.java`
- `ReservationMigrationIT.java`

**Missing:**
- Integration test for allocation (`AllocationIT.java` exists but not verified)
- Two-replica Docker Compose deployment with NGINX
- Actual cross-replica verification tests
- Reproducible SIGKILL crash recovery script

**Next actions:**
1. Inspect uncommitted changes and existing allocation implementation
2. Run Maven verify to check current test status
3. Complete missing allocation tests if needed
4. Implement two-replica Docker Compose with NGINX
5. Implement crash recovery verification
6. Create Phase 4 implementation report
