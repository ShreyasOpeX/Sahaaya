# Phase 2 implementation report

**Review baseline** · `feature/reservation-lifecycle`, commit `d74e8f48195e5937f752b73b502e394e17bb657f`.

Phase 2 exposes atomic cart reservations through HTTP, persists the original response alongside each completed operation, and returns inventory to its original nodes when a hold expires. PostgreSQL owns stock, reservation state and idempotency. One application instance and one PostgreSQL instance run in Compose.

The initial branch inspection found five modified tracked files and fourteen untracked Phase 2 files. Implementation continued from that working tree. The final tracked baseline is still the Phase 1 commit. The review set contains eight modified tracked files and twenty-one new files, including this report. The index is empty of staged changes. All Git inspections were read-only.

## Persistence and schema

The module adds only `spring-boot-starter-data-jpa` under the Spring Boot 3.5.16 parent. It resolves Spring Data JPA 3.5.13 and Hibernate ORM 6.6.53.Final. Existing direct dependency versions and the Java 21, Maven 3.9.12, PostgreSQL 16.13 and Flyway 11.7.2 baselines were retained.

A single explicitly configured `JpaTransactionManager` uses the injected `EntityManagerFactory` and the pooled DataSource used by JDBC. Holding the Hibernate connection permits Spring to prepare explicit READ COMMITTED transactions. Flyway migrates before Hibernate validates. ORM JDBC time is UTC, Open Session in View is off, and both the second-level and query caches are off. The shared-transaction test flushed a test entity into the SKU table, inserted an inventory row through JDBC referencing that uncommitted SKU, then forced rollback. Both rows were absent in a new transaction.

A reservation has a lazy, unidirectional collection of immutable lines joined by `reservation_id`. The embedded key explicitly maps `reservation_id`, `sku_id` and `node_id`. There are no cascades. The read repository exposes one read-only fetch-join method. The GET DTO uses ordered lines, persisted timestamps and eligibility computed with PostgreSQL statement time. Each HTTP GET reads in a new persistence context. JDBC writers never load a JPA reservation into their write transaction. The warmed-up read test observed **one prepared statement** for a post-expiration GET of a multi-node reservation.

V2 replaces V1's HELD-only status constraint, adds nullable `expired_at timestamptz` and adds a partial B-tree on `(expires_at, id) WHERE status = 'HELD'`. V1 continues to require `expires_at > created_at`. The new check requires HELD with no processing timestamp or EXPIRED with `expired_at >= expires_at`. A migration test upgraded a populated V1 database, retained the hold and its quantities, and exercised the database checks. The existing Compose database had no reservation headers before migration.

The new table uses a composite primary key on text operation scope and a C-collated `varchar(128)` key. It checks a nonblank trimmed key and a 32-byte fingerprint. IN_PROGRESS requires null completion time and null response fields. COMPLETED requires completion time, a 100–599 HTTP status, body bytes and a nonblank content type. A 201 also requires a nonblank Location. The creation time defaults to the database wall clock. Exact column definitions, nullability and checks are in the migration. [V2 DDL](../inventory-service/src/main/resources/db/migration/V2__reservation_lifecycle_and_idempotency.sql)

## Creation and replay

The controller validates the key and request envelope. The same normalization used by the internal Phase 1 service checks the cart, combines duplicate quantities using checked 32-bit addition, and sorts SKU IDs. The fingerprint is SHA-256 over consecutive big-endian pairs of 8-byte SKU ID and 4-byte total quantity. A case-sensitive key belongs to the global CREATE_RESERVATION operation in this assessment. Each distinct completed entry is retained indefinitely.

A READ COMMITTED transaction first attempts the unique-key insert shown below. A collision can block on the owner's transaction. A winning rollback allows the waiter to insert. After a winning commit, a separate SELECT sees the completed row using a fresh statement snapshot. A matching digest replays the original bytes and headers. A mismatch returns 409 and leaves the record intact.

On a new claim, the service validates catalogue membership and plans under the established stock locks. It handles typed unknown-SKU and insufficient-stock rejections only during planning. Success persists the locked plan, header and lines. The application serializes the DTO once, completes the claim and returns from the transaction before the controller sends the result. Exceptions from writing, serialization or commit propagate. Every stock transfer and the claim share this boundary.

```sql
INSERT INTO idempotency_record(operation_scope, idempotency_key, request_fingerprint, execution_status)
VALUES ('CREATE_RESERVATION', ?, ?, 'IN_PROGRESS')
ON CONFLICT (operation_scope, idempotency_key) DO NOTHING;

SELECT request_fingerprint, http_status, response_body, response_content_type, response_location
FROM idempotency_record WHERE operation_scope = 'CREATE_RESERVATION' AND idempotency_key = ?
AND execution_status = 'COMPLETED';

UPDATE idempotency_record SET execution_status = 'COMPLETED', http_status = ?, response_body = ?,
    response_content_type = ?, response_location = ?, completed_at = clock_timestamp()
WHERE operation_scope = 'CREATE_RESERVATION' AND idempotency_key = ? AND execution_status = 'IN_PROGRESS';
```

## Expiration and lock order

A sweep defaults to a one-second fixed delay and a maximum of 100 reservations. The scheduler itself holds no transaction. Each call to the proxied processor opens one READ COMMITTED transaction, selects one due header with SKIP LOCKED, locks the positions from its historical lines in ascending SKU/node order, and transfers those quantities back to available. Each release and the terminal status update must affect one row. Missing ownership, a short reserved balance, a failed transition or a database exception rolls the whole reservation back. An unexpected failure ends the sweep and emits an error log. The normal fixed delay bounds the retry rate.

The deadline query and the final state transition both test persisted HELD state and PostgreSQL time. Checkout eligibility is false as soon as the statement time reaches the deadline. A due HELD reservation still contributes to reserved inventory. The future checkout claim must take the header lock and check time and ownership before changing state. All operations on existing reservations take the header lock before ordered inventory locks. Creation locks inventory and then inserts a new UUID header.

```sql
SELECT id FROM reservation WHERE status = 'HELD' AND expires_at <= statement_timestamp()
ORDER BY expires_at, id LIMIT 1 FOR UPDATE SKIP LOCKED;

SELECT i.sku_id, i.node_id, l.quantity FROM reservation_line l
JOIN inventory i USING (sku_id, node_id) WHERE l.reservation_id = ?
ORDER BY i.sku_id, i.node_id FOR UPDATE OF i;

UPDATE inventory SET available_quantity = available_quantity + ?, reserved_quantity = reserved_quantity - ?
WHERE sku_id = ? AND node_id = ? AND ? > 0 AND reserved_quantity >= ?;

UPDATE reservation SET status = 'EXPIRED', expired_at = clock_timestamp()
WHERE id = ? AND status = 'HELD' AND expires_at <= statement_timestamp();
```

## HTTP contract

Send one `Idempotency-Key` header with a nonblank value of at most 128 characters and a JSON body to `POST /reservations`. A valid hold returns 201, `Content-Type: application/json` and a relative Location. `GET /reservations/{id}` returns 200 with the persisted state, nullable `expiredAt`, checkout eligibility and ordered position quantities. GET of an unknown UUID returns 404. The README contains complete request and response examples, configuration and error codes. [API examples](../README.md#reservation-api)

The live verification used the following request and received the illustrated creation fields. Its key and fixture have since been removed.

```http
POST /reservations
Content-Type: application/json
Idempotency-Key: phase2-smoke-4606749075222

{"lines":[{"skuId":4606749075222,"quantity":2}]}
```

```http
HTTP/1.1 201 Created
Content-Type: application/json
Location: /reservations/ab6d6ee7-ade1-4b44-9bdf-e2fb4b7005ec

{"reservationId":"ab6d6ee7-ade1-4b44-9bdf-e2fb4b7005ec","status":"HELD","createdAt":"2026-12-04T13:39:33.607838Z","expiresAt":"2026-12-04T13:44:33.607838Z","lines":[{"skuId":4606749075222,"nodeId":4606749075222,"quantity":2}]}
```

Malformed JSON, invalid keys and carts that cannot be normalized fail before claiming. A recorded `400 UNKNOWN_SKU` or `409 OUT_OF_STOCK` replays even after the catalogue or stock changes. A new logical attempt uses a new key. Different normalized content for the same key returns `409 IDEMPOTENCY_KEY_CONFLICT`. Exceptions during execution return a generic 500 JSON error without SQL or internal messages. A client can retry an infrastructure failure or ambiguous network outcome with its original key.

## Verification on 4 December 2026

`JAVA_HOME` was set to the installed Java 21 JDK for Maven. `.\mvnw.cmd -B -ntp clean verify` completed with **35 tests, 0 failures, 0 errors, 0 skipped**. Total Maven time was 1 minute 33 seconds. Failsafe produced per-suite XML and text under `inventory-service/target/failsafe-reports/`.

| Suite | Passed | Evidence |
| --- | ---: | --- |
| FoundationIT | 2 | Database, Flyway, validation and real HTTP health probes |
| ReservationIT | 12 | Existing Phase 1 coverage, including the 100-buyer stock race, ordering and rollback |
| ReservationApiIT | 10 | A–H and S, including validation boundaries and case-sensitive keys |
| ReservationExpiryIT | 8 | J–P, R and T, including a locked-oldest candidate and single-query JPA GET |
| ScheduledExpiryIT | 1 | I, actual scheduler with a 200 ms lifetime |
| HybridTransactionIT | 1 | Q, flushed JPA and JDBC writes rolled back together |
| ReservationMigrationIT | 1 | Populated V1 upgrade and invalid lifecycle/response shapes |

| Concurrent workload | Observed in the final clean run |
| --- | --- |
| Phase 1, 100 requests for 8 reservable units | 8 commits, 92 stock rejections |
| 50 HTTP requests, one key and payload | 50 identical 201 results, one header, one completed claim, one two-unit stock transfer |
| Two overlapping requests, original paused after key acquisition | PostgreSQL blocking graph showed the duplicate waiting on the original. A third connection observed zero committed claims or reservations before release. Both HTTP results matched after commit |
| 8 worker transactions, one due hold | 1 expiration, 7 empty selections |
| 12 worker calls, five overlapping due carts | 5 expirations. All positions restored and historical carts retained |
| 12 new one-unit HTTP requests and 12 worker calls with four due two-unit holds | 11 created, 1 OUT_OF_STOCK, 4 expired. The split can vary with scheduling |

Independent SQL reconciled initial, available, reserved, sold and safety counters against HELD ownership. It checked complete carts and position quantities, orphan lines, headers without lines, incomplete claims and durable references from all stored successful responses. The rollback tests used database triggers that fire only after observing prior writes. The failed creation left zero headers, lines and keys and restored stock. The failed release retained all original holds and succeeded on retry. Post-expiry POST replay preserved the original 201 bytes and Location while JPA returned EXPIRED.

### Commands and deployment

| Command or inspection | Result |
| --- | --- |
| `git status --short --branch`, `git branch --show-current`, `git log`, `git show --stat HEAD` | Required branch and committed Phase 1 confirmed before edits |
| `docker compose config --quiet` | Exit 0 |
| `docker compose up --build -d --wait` | Exit 0. Rebuilt the application. PostgreSQL continued running on the original volume |
| `docker compose ps` and container mount inspection | Application and database healthy on host ports 8080 and 15432. PostgreSQL mounted `sahaaya_postgres-data` |
| PostgreSQL `SHOW server_version`, `pg_control_system()`, Flyway history and psql schema inspection | PostgreSQL 16.13. Same system identifier `7715330244145782822` before and after. V1 checksum `835173908` and V2 checksum `177337365`, both successful. Inspected live constraints and partial index |
| Local health, liveness and readiness GET | Each returned HTTP 200 and `status: UP`. Hibernate schema validation succeeded during startup |
| Read-only V1 blob comparison | Both HEAD and the working file hashed to `3085a8f9397f0e6f5fe24b482b54ac4226123550` |
| `git diff --check`, `git diff --cached --name-only` and final status | Whitespace check clean. No staged paths. See inventory below |

The live smoke run used one uniquely tagged SKU and node, one inventory position with five units (one protected), and one key. POST created reservation `ab6d6ee7-ade1-4b44-9bdf-e2fb4b7005ec` at `2026-12-04T13:39:33.607838Z` with a deadline of `13:44:33.607838Z`. GET returned HELD and eligible, with two units reserved. During the five-minute wait, verification polled the database without sending an application request. The scheduled worker committed the release and recorded a processing timestamp 342.243 ms after the deadline. Available returned to five, reserved to zero and sold stayed zero. GET returned EXPIRED and ineligible. A repeat POST returned 201 with identical bytes, content type and Location. Cleanup used the exact verification key, its stored reservation UUID and the unique SKU/node IDs. Only the fixture's lines, header, key, position, SKU and node were removed, and the cleanup check found zero residual fixture rows. A separate live SQL reconciliation found zero invalid inventory positions, zero incomplete claims and zero remaining rows for the verification reservation, its lines and its key.

### Issues resolved during verification

The initial Phase 2 draft mapped the reservation line foreign key under two logical names. Hibernate rejected the mapping before startup. Explicit physical column names on the embedded key resolved the collision, and the 14 original tests then passed. The first new HTTP concurrency test also needed an explicit generic result type for Java to infer the nested callable's return type. Review also identified Jackson's permissive handling of additional top-level JSON values. Enabling trailing-token validation and extending the malformed-input test prevents such a request from acquiring a key. The final clean build compiled both production and test sources for Java 21.

## Trade-offs and Phase 3 review

Row locks and database uniqueness coordinate across connections. The tests exercise one application context with independent transactions and a single deployed application instance. Cross-process contention remains a future evaluation. Hot SKUs and in-flight duplicate keys can tie up connections. The fixed-delay worker can accumulate lag under load, and a repeatedly failing oldest reservation can delay subsequent work. Historical lines and completed response bytes consume storage over time.

The global key scope and UUID-based retrieval are suitable for the local assessment. Production needs authenticated caller scoping and access checks. The current node-order allocation assumes pre-provisioned stable inventory positions. Destination and optimized allocation belong to a later contract.

Short database-only creation allows the claim, stock and response to commit together. A payment provider has an independent outcome that survives local transaction loss. Phase 3 must settle the checkout request and destination, reservation ownership transition, durable saga state, provider idempotency and lookup, unknown-outcome handling, compensation, and safe recovery after interruption. The engineering worksheet records these proposals for review. [Engineering decisions](engineering-decisions.md)

## Repository tree

Source and configuration files below exclude Git internals and generated build output.

```text
Sahaaya/
├── .dockerignore
├── .env.example
├── .gitattributes
├── .gitignore
├── .mvn/
│   └── wrapper/
│       └── maven-wrapper.properties
├── Dockerfile
├── README.md
├── docker-compose.yml
├── docs/
│   ├── engineering-decisions.md
│   └── phase-2-implementation-report.md
├── harness/
│   └── README.md
├── inventory-service/
│   ├── pom.xml
│   └── src/
│       ├── main/
│       │   ├── java/
│       │   │   └── com/
│       │   │       └── sahaaya/
│       │   │           ├── SahaayaApplication.java
│       │   │           ├── config/
│       │   │           │   └── PersistenceConfiguration.java
│       │   │           ├── idempotency/
│       │   │           │   ├── IdempotencyRepository.java
│       │   │           │   └── StoredResponse.java
│       │   │           ├── inventory/
│       │   │           │   ├── FulfilmentNode.java
│       │   │           │   ├── InventoryPosition.java
│       │   │           │   ├── InventoryRepository.java
│       │   │           │   └── Sku.java
│       │   │           └── reservation/
│       │   │               ├── IdempotentReservationService.java
│       │   │               ├── RequestedCartLine.java
│       │   │               ├── Reservation.java
│       │   │               ├── ReservationException.java
│       │   │               ├── ReservationRepository.java
│       │   │               ├── ReservationResult.java
│       │   │               ├── ReservationService.java
│       │   │               ├── ReservedInventoryLine.java
│       │   │               ├── api/
│       │   │               │   ├── ReservationAdvice.java
│       │   │               │   ├── ReservationController.java
│       │   │               │   └── ReservationResponses.java
│       │   │               ├── expiry/
│       │   │               │   ├── ExpirationProcessor.java
│       │   │               │   └── ExpirationWorker.java
│       │   │               └── persistence/
│       │   │                   ├── ReservationEntity.java
│       │   │                   ├── ReservationLineEntity.java
│       │   │                   └── ReservationReader.java
│       │   └── resources/
│       │       ├── application.yml
│       │       └── db/
│       │           └── migration/
│       │               ├── V1__inventory_and_reservations.sql
│       │               └── V2__reservation_lifecycle_and_idempotency.sql
│       └── test/
│           ├── java/
│           │   └── com/
│           │       └── sahaaya/
│           │           ├── FoundationIT.java
│           │           └── reservation/
│           │               ├── HybridTransactionIT.java
│           │               ├── InventoryInvariants.java
│           │               ├── LifecycleFixture.java
│           │               ├── ReservationApiIT.java
│           │               ├── ReservationExpiryIT.java
│           │               ├── ReservationIT.java
│           │               ├── ReservationMigrationIT.java
│           │               └── ScheduledExpiryIT.java
│           └── resources/
│               └── application.properties
├── mvnw
├── mvnw.cmd
└── pom.xml
```

## Suggested manual commits

Paths are relative to the repository root. Each file appears once in the order proposed for review.

### 1. `feat(persistence): map reservation reads and migrate lifecycle state`

- modified `inventory-service/pom.xml`
- new `inventory-service/src/main/java/com/sahaaya/config/PersistenceConfiguration.java`
- modified `inventory-service/src/main/java/com/sahaaya/reservation/Reservation.java`
- new `inventory-service/src/main/java/com/sahaaya/reservation/persistence/ReservationEntity.java`
- new `inventory-service/src/main/java/com/sahaaya/reservation/persistence/ReservationLineEntity.java`
- new `inventory-service/src/main/java/com/sahaaya/reservation/persistence/ReservationReader.java`
- modified `inventory-service/src/main/resources/application.yml`
- new `inventory-service/src/main/resources/db/migration/V2__reservation_lifecycle_and_idempotency.sql`

### 2. `feat(reservation): create and replay idempotent HTTP reservations`

- new `inventory-service/src/main/java/com/sahaaya/idempotency/IdempotencyRepository.java`
- new `inventory-service/src/main/java/com/sahaaya/idempotency/StoredResponse.java`
- new `inventory-service/src/main/java/com/sahaaya/reservation/IdempotentReservationService.java`
- modified `inventory-service/src/main/java/com/sahaaya/reservation/ReservationRepository.java`
- modified `inventory-service/src/main/java/com/sahaaya/reservation/ReservationService.java`
- new `inventory-service/src/main/java/com/sahaaya/reservation/api/ReservationAdvice.java`
- new `inventory-service/src/main/java/com/sahaaya/reservation/api/ReservationController.java`
- new `inventory-service/src/main/java/com/sahaaya/reservation/api/ReservationResponses.java`

### 3. `feat(reservation): expire due holds and release owned inventory`

- new `inventory-service/src/main/java/com/sahaaya/reservation/expiry/ExpirationProcessor.java`
- new `inventory-service/src/main/java/com/sahaaya/reservation/expiry/ExpirationWorker.java`
- new `inventory-service/src/test/resources/application.properties`

### 4. `test(reservation): verify lifecycle concurrency, migration and rollback`

- new `inventory-service/src/test/java/com/sahaaya/reservation/HybridTransactionIT.java`
- modified `inventory-service/src/test/java/com/sahaaya/reservation/InventoryInvariants.java`
- new `inventory-service/src/test/java/com/sahaaya/reservation/LifecycleFixture.java`
- new `inventory-service/src/test/java/com/sahaaya/reservation/ReservationApiIT.java`
- new `inventory-service/src/test/java/com/sahaaya/reservation/ReservationExpiryIT.java`
- new `inventory-service/src/test/java/com/sahaaya/reservation/ReservationMigrationIT.java`
- new `inventory-service/src/test/java/com/sahaaya/reservation/ScheduledExpiryIT.java`

### 5. `docs(reservation): document API, transaction decisions and verification`

- modified `README.md`
- modified `docs/engineering-decisions.md`
- new `docs/phase-2-implementation-report.md`

## Proposed pull request

**Title** · `feat: implement reservation lifecycle, distributed idempotency and hybrid persistence`

**Description**

Adds public reservation creation and retrieval to the inventory service. PostgreSQL coordinates duplicate creates through a unique operation/key claim in the same transaction as inventory and ownership. Replay preserves original body bytes, status, content type and Location for successful and terminal business outcomes. Flyway V2 extends reservation lifecycle state and adds the replay ledger.

Spring Data JPA fetches the current reservation and ordered lines with database-time eligibility. JDBC retains stock locks, guarded transfers and lifecycle writes. A scheduled worker claims due reservations individually with SKIP LOCKED and returns each quantity to its recorded node under the common lock order.

Verified with Java 21 and PostgreSQL 16.13. The clean Maven build passed 35 integration tests with zero failures or skips. Fifty simultaneous same-key HTTP calls returned identical 201 responses and created one hold. Eight workers targeting one due hold released it once. Triggered late failures and a flushed JPA/JDBC rollback preserved inventory and ownership. Compose applied V2 in place, retained the existing database volume, and returned HTTP 200 UP for readiness.

Review the global assessment key scope, indefinite retention and worker backlog behavior. Verification covered one running application instance and independent database transactions. Checkout and external payment recovery remain Phase 3 work.
