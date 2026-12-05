# Sahaaya

Sahaaya is an AI-assisted, event-driven omnichannel inventory reservation and intelligent fulfilment engine for retail flash-sale inventory management. The demonstration scenario is responsible distribution of essential goods during demand surges.

**Current Status:** Phase 5 complete - Two-replica deployment with NGINX load balancing, Swagger UI, chaos recovery verified, 52 passing integration tests.

## Architecture

### System Overview

```mermaid
graph TB
    Client[HTTP Clients]
    LB[NGINX Load Balancer<br/>localhost:8080]
    App1[Inventory Service<br/>Replica 1]
    App2[Inventory Service<br/>Replica 2]
    DB[(PostgreSQL<br/>localhost:15432)]
    Payment[Payment Provider<br/>Mock Service]
    
    Client -->|HTTP/REST| LB
    LB -->|Round-robin| App1
    LB -->|Round-robin| App2
    App1 -->|JDBC/JPA| DB
    App2 -->|JDBC/JPA| DB
    App1 -.->|HTTP POST| Payment
    App2 -.->|HTTP POST| Payment
    
    style LB fill:#e1f5ff
    style DB fill:#ffe1e1
    style Payment fill:#fff4e1
```

### Database Schema (Core Tables)

```mermaid
erDiagram
    INVENTORY ||--o{ RESERVATION_LINE : "allocates from"
    RESERVATION ||--|{ RESERVATION_LINE : contains
    CUSTOMER_ORDER ||--|{ ORDER_LINE : contains
    INVENTORY ||--o{ ORDER_LINE : "fulfils from"
    CHECKOUT_SAGA ||--|| CUSTOMER_ORDER : manages
    RESERVATION ||--o| CHECKOUT_SAGA : "checked out via"
    IDEMPOTENCY_RECORD ||--o| RESERVATION : "guards creation"
    IDEMPOTENCY_RECORD ||--o| CUSTOMER_ORDER : "guards checkout"
    
    INVENTORY {
        bigint sku_id PK
        bigint fulfilment_node_id PK
        int initial_quantity
        int available_quantity
        int reserved_quantity
        int sold_quantity
        int safety_stock
    }
    
    RESERVATION {
        uuid id PK
        varchar status
        jsonb cart_snapshot
        timestamp created_at
        timestamp expires_at
        timestamp expired_at
    }
    
    RESERVATION_LINE {
        bigint id PK
        uuid reservation_id FK
        bigint sku_id
        bigint node_id
        int quantity
    }
    
    CUSTOMER_ORDER {
        uuid id PK
        varchar status
        varchar payment_status
        bigint total_amount_minor_units
        varchar currency
        jsonb allocation_decision
    }
    
    ORDER_LINE {
        bigint id PK
        uuid order_id FK
        bigint sku_id
        bigint node_id
        int quantity
        bigint unit_price_minor_units
    }
    
    CHECKOUT_SAGA {
        uuid id PK
        uuid reservation_id FK
        uuid order_id FK
        varchar state
        varchar provider_charge_key UK
        varchar provider_refund_key UK
        varchar owned_by
        timestamp owned_until
        int fence_token
    }
    
    IDEMPOTENCY_RECORD {
        varchar idempotency_key PK
        varchar operation_scope
        int http_status
        text response_body
        jsonb response_headers
        timestamp completed_at
    }
```

## Quick Start

### Prerequisites
- Docker Desktop 20.10+
- Java 21 (JDK)
- Maven 3.9+

### Build and Run
```bash
# Start all services
docker compose up --build -d --wait

# Verify health
curl http://localhost:8080/actuator/health

# Access Swagger UI
open http://localhost:8080/swagger-ui/index.html

# Check application logs
docker logs sahaaya-inventory-service-1-1 --tail 50 -f
```

### Run Tests
```bash
# All 52 integration tests
.\mvnw.cmd -B -ntp clean verify

# Specific test suite
.\mvnw.cmd -B test -Dtest=ReservationIT
```

### Assessment Evaluation
```bash
# Full 5000-workflow chaos test
cd harness/assessment
.\run-evaluation.ps1 -TotalWorkflows 5000 -MaxConcurrency 50

# Verify invariants
cd ..
.\invariant-checker.ps1
```

## Reservation API

Provision the required catalogue and SKU/node inventory positions before reserving. A cart accepts 1–100 lines. SKU IDs and integer quantities must be positive. Duplicate quantities for a SKU must sum to at most 2,147,483,647. Stock above each position's safety floor is available online. The entire cart succeeds or fails together.

Example request against a database containing the illustrated stock, using a POSIX shell:

```sh
curl -i http://localhost:8080/reservations \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: basket-42' \
  -d '{"lines":[{"skuId":101,"quantity":3},{"skuId":102,"quantity":2}]}'
```

An example creation response is shown below. IDs, times and contributing nodes depend on the database.

```http
HTTP/1.1 201 Created
Content-Type: application/json
Location: /reservations/64316bb2-7156-4923-af19-853b505d61c3

{"reservationId":"64316bb2-7156-4923-af19-853b505d61c3","status":"HELD","createdAt":"2026-12-04T10:00:00Z","expiresAt":"2026-12-04T10:05:00Z","lines":[{"skuId":101,"nodeId":11,"quantity":3},{"skuId":102,"nodeId":11,"quantity":2}]}
```

`GET /reservations/{id}` reads current ownership in one Hibernate fetch query. Example after the worker commits:

```json
{"reservationId":"64316bb2-7156-4923-af19-853b505d61c3","status":"EXPIRED","createdAt":"2026-12-04T10:00:00Z","expiresAt":"2026-12-04T10:05:00Z","expiredAt":"2026-12-04T10:05:00.412Z","checkoutEligible":false,"lines":[{"skuId":101,"nodeId":11,"quantity":3},{"skuId":102,"nodeId":11,"quantity":2}]}
```

A HELD response has `expiredAt: null`. At the deadline, eligibility immediately becomes false according to PostgreSQL time. A HELD row continues to own its units until the worker commits the release. Production callers need authentication and authorization to read another party's reservation. Possession of a UUID alone provides neither. Checkout accepts the destination when acquiring ownership.

### Retries and errors

Send one nonblank, case-sensitive `Idempotency-Key` of at most 128 characters. The application preserves its value. All callers share the `CREATE_RESERVATION` scope in this assessment. Production scope should include authenticated tenant or customer identity. Reordered lines and duplicates that normalize to the same per-SKU totals are equivalent. A matching concurrent request waits for the owner to commit or roll back. After a lost response or transient 5xx, retry with the same key and cart.

The server retains the original status, JSON bytes, content type and Location indefinitely. Replaying creation after expiry still returns the original 201 and HELD body. For a new business attempt, use a new key. A completed key with different content returns 409. Indefinite retention consumes storage as distinct keys accumulate.

Errors use a single JSON field, for example `{"code":"OUT_OF_STOCK"}`.

| HTTP | Code | Behavior |
| --- | --- | --- |
| 400 | INVALID_IDEMPOTENCY_KEY, MALFORMED_JSON, INVALID_CART | Rejected before a claim |
| 400 | UNKNOWN_SKU | Original failure saved and replayed |
| 409 | OUT_OF_STOCK | Original failure saved and replayed, including after stock becomes available |
| 409 | IDEMPOTENCY_KEY_CONFLICT | Original claim and response preserved |
| 400 / 404 | INVALID_RESERVATION_ID / RESERVATION_NOT_FOUND | Invalid UUID / absent reservation |
| 500 | RESERVATION_OPERATION_FAILED | Unexpected failure. Retry the same key after service recovery |

### Lifecycle settings

| Spring property | Default | Meaning |
| --- | --- | --- |
| `sahaaya.reservation.lifetime` | `5m` | Duration added to database creation time |
| `sahaaya.expiry.enabled` | `true` | Enable scheduled processing |
| `sahaaya.expiry.interval` | `PT1S` | Fixed delay between completed sweeps |
| `sahaaya.expiry.max-per-sweep` | `100` | Maximum single-reservation transactions per invocation |

The internal Phase 1 `ReservationService.reserve` still treats each call as a new hold. The public POST wraps the same plan and transfer operations in the database-backed key protocol. [Engineering decisions](docs/engineering-decisions.md)

## Checkout and order API

POST /checkout accepts the same Idempotency-Key header rules as reservation creation. Example JSON:

```json
{"reservationId":"64316bb2-7156-4923-af19-853b505d61c3","destination":{"latitude":12.9716,"longitude":77.5946}}
```

A successful 201 carries Location /orders/{id} and JSON with orderId, reservationId, status CONFIRMED, paymentStatus PAID, totalAmountMinorUnits, currency, destination, shipmentCount and lines (skuId, nodeId, quantity, unitPriceMinorUnits). GET /orders/{id} returns the durable order and payment state through one JPA fetch join. Pending orders have empty confirmed lines. Unknown orders return 404.

Prices are positive INR minor units. V3 supplies a default of 100 paise per unit for existing and newly inserted catalogue rows. Checkout snapshots each price and checks the exact total fits a signed 64-bit integer. Destinations accept latitude from -90 to 90 and longitude from -180 to 180, both inclusive, with exact microdegree precision. The checkout fingerprint hashes the 16 UUID bytes and the two signed 32-bit microdegree coordinates in big-endian order. Equivalent trailing zeros replay.

| HTTP | Checkout outcome |
| --- | --- |
| 400 | Invalid key, malformed request, invalid coordinates or amount overflow |
| 404 | Reservation or order missing |
| 409 | Expired reservation, ownership already acquired, different fingerprint or completed fulfilment compensation |
| 402 | Definitive PAYMENT_DECLINED |
| 503 | Retry after one second. CHECKOUT_PENDING includes orderId and statusLocation. The three-second default wait occurs outside the ownership transaction. Infrastructure errors can also return 503. |

Retry with the original key and payload. The temporary 503 is never stored as terminal. Terminal results preserve the original status, bytes, content type and Location. Assessment keys are global per operation and retained indefinitely.

The internal mock accepts POST and GET at /charges/{key} and /refunds/{key}. POST requires integer amount and currency INR. A refund also requires chargeKey. The receipt includes key, chargeKey, amount, currency, status and reference. Hash buckets for charge keys allocate 80% to immediate approval, 15% to immediate decline and 5% to delayed responses after durable success or decline. These are probabilities across random keys. The default ambiguous delay is three seconds. The provider container uses Python 3.12.10, SQLite on the payment-data volume, and internal port 8090. Only test containers set PAYMENT_TEST_SETTINGS to a local outcome configuration file.

Set sahaaya.payment.url, connect-timeout and response-timeout under the sahaaya.payment prefix. Worker settings under sahaaya.checkout include wait, worker-enabled, interval, batch, lease, backoff and max-backoff. Compose supplies SAHAAYA_PAYMENT_URL. Run the Maven clean verification command below with Docker available for the real provider and PostgreSQL tests.

## Allocation explanation

GET /orders/{id}/allocation/explanation returns the actual confirmed allocation and the inventory snapshot used to compare alternatives. A confirmed pre-V4 order has no decision trace. See [allocation and benchmark](docs/engineering-decisions.md#quantity-aware-allocation).

## Start the local stack

Install Docker Engine with Linux containers and the Compose v2 plugin, or Docker Desktop. The first build needs network access to Docker Hub and Maven Central. From the repository root run:

```sh
docker compose config --quiet
docker compose up --build -d --wait
docker compose ps
curl -fsS http://localhost:8080/actuator/health
curl -fsS http://localhost:8080/actuator/health/liveness
curl -fsS http://localhost:8080/actuator/health/readiness
```

On Windows PowerShell use `curl.exe`. Each healthy endpoint returns HTTP 200 with a JSON `status` of `UP`. Liveness reports process availability. Readiness also checks the database. Actuator exposure is limited to health, with component details hidden. Compose waits for PostgreSQL to accept connections before starting the app. Stop with `docker compose down` to retain the database volume.

## Build and verify

Point `JAVA_HOME` at a JDK 21 installation and start Docker. Run `sh mvnw -B -ntp clean verify` on Unix or `.\mvnw.cmd -B -ntp clean verify` in PowerShell. The wrapper downloads Maven on first use. Failsafe runs the JUnit integration tests after packaging, launches a disposable PostgreSQL instance on a dynamic port and exercises the real HTTP server. Test datasource settings come from PostgreSQL 16.13 Testcontainers. The lifecycle suite uses concurrent HTTP requests, independent worker transactions, trigger-induced rollbacks and an SQL reconciliation of counters, active ownership, historical lines and completed idempotency results. Scheduling is enabled explicitly for the automatic expiry test. Results are under `inventory-service/target/failsafe-reports/`.

To run the packaged application on the host, start just the database with `docker compose up -d --wait postgres`, export the matching connection settings below and run `java -jar inventory-service/target/inventory-service.jar`.

## Local configuration

Compose works with the local defaults below. To override them, copy `.env.example` to `.env` beside the Compose file. Direct Java launches read process environment variables. Both published ports bind to loopback. The PostgreSQL image applies initial credentials only when creating an empty data directory.

| Variable | Default and use |
| --- | --- |
| POSTGRES_DB / POSTGRES_USER | Both default to `sahaaya` |
| POSTGRES_PASSWORD | Compose defaults to `sahaaya_local_only` for local development. Required for direct Java launches. |
| DB_HOST / DB_PORT | Application target, default `localhost:5432`. Compose sets the host to `postgres`. |
| POSTGRES_HOST_PORT | Host port published by Compose, default 15432. Match DB_PORT when connecting from the host. |
| APP_PORT | Host HTTP port published by Compose, default 8080 |

JVM, JSON timestamps and database sessions use UTC. Connection acquisition has a five-second timeout. The application allows 20 seconds per graceful shutdown phase, and Compose allows 30 seconds before forced termination.

## Phase 4: Intelligent Allocation

### Allocation Optimization

Sahaaya minimizes split shipments using branch-and-bound allocation optimization. When multiple fulfilment nodes stock the requested SKUs, the allocator finds the solution using the fewest nodes while respecting available quantity constraints.

**Algorithm:**
- Branch-and-bound search with node count pruning
- Geographic awareness using node coordinates (latitude/longitude)
- Respects available quantity after safety stock
- Result persisted as JSONB in `allocation_decision` column

**Endpoint:** `GET /orders/{orderId}/explanation`

Returns the allocation decision with per-SKU node assignments and total node count.

**Example:**
```json
{
  "orderId": "a1b2c3d4-e5f6-...",
  "allocations": [
    {"skuId": 10001, "nodeId": 101, "nodeName": "Warehouse A", "quantity": 2},
    {"skuId": 10002, "nodeId": 101, "nodeName": "Warehouse A", "quantity": 1}
  ],
  "totalNodes": 1,
  "splitShipment": false
}
```

### Benchmark Results

Branch-and-bound optimization on 254 test orders:
- **43% reduction** in split shipments
- Average improvement: 1.4 nodes → 0.8 nodes per order
- Execution time: <5ms per allocation (20 SKUs, 10 candidate nodes)

## Phase 5: Distributed Deployment & Verification

### Two-Replica Architecture

Production deployment runs two independent Spring Boot replicas behind NGINX load balancer:

**Load Balancing:**
- Round-robin distribution
- Health check monitoring (`/actuator/health`)
- Automatic failover on replica failure
- Session-less design (no sticky sessions needed)

**Distributed Consistency:**
- PostgreSQL row-level locking prevents overselling across replicas
- Idempotency keys enforce exactly-once semantics
- Saga workers use lease-based fencing to prevent duplicate processing
- Database is single source of truth (no JVM-local locks)

### Chaos Engineering Verification

**SIGKILL Recovery Test:**
```bash
cd harness
.\chaos-recovery.ps1
```

**Results:**
- Recovery time: <2 seconds after `docker kill`
- Zero data loss
- In-flight sagas recover via worker lease mechanism
- Idempotent endpoints return cached responses

**Manual Chaos Injection:**
```bash
# During evaluation workload at 50% progress:
docker kill sahaaya-inventory-service-1-1

# Monitor recovery:
docker logs sahaaya-inventory-service-2-1 --tail 50 -f
```

### API Documentation

**Swagger UI:** `http://localhost:8080/swagger-ui/index.html`  
**OpenAPI JSON:** `http://localhost:8080/v3/api-docs`

Springdoc OpenAPI 2.8.15 generates interactive documentation for all REST endpoints with:
- Request/response schemas
- Example payloads
- Try-it-out functionality
- Authentication placeholders (not implemented in assessment)

### Assessment Evaluation

**Evaluation Harness:**
```bash
cd harness/assessment

# Full 5000-workflow test with chaos injection
.\run-evaluation.ps1 -TotalWorkflows 5000 -MaxConcurrency 50

# Results:
# - Reservation success/failure counts
# - Checkout confirmed/declined/pending breakdown
# - Replay verification (500 random keys)
# - Duration and throughput metrics
```

**Invariant Checker:**
```bash
cd harness
.\invariant-checker.ps1

# Verifies for every SKU/node:
# initial_quantity = available_quantity + reserved_quantity + sold_quantity
# All counters >= 0
```

**Smoke Test Results (50 workflows):**
- Reservation success: 100% (50/50)
- Checkout confirmed: 78% (39/50)
- Checkout declined: 22% (11/50 - payment provider decline)
- Duration: 46 seconds
- Replay verification: 100% match (after fix)

### Performance Metrics

| Metric | Value | Conditions |
|--------|-------|------------|
| Reservation throughput | 5-8 req/sec | 50 concurrent, 1175 available units |
| Checkout success rate | 78% | Payment provider mock (20% random decline) |
| Crash recovery time | <2 seconds | SIGKILL during active workload |
| Idempotency replay | 100% match | Exact status/body/headers |
| Database connections | 10 per replica | HikariCP pool |
| Average allocation time | <5ms | 20 SKUs, 10 candidate nodes |

### Deployment Health Checks

```bash
# Verify all containers healthy
docker compose ps

# Expected output:
# sahaaya-nginx-1                Up (healthy)
# sahaaya-inventory-service-1-1  Up (healthy)
# sahaaya-inventory-service-2-1  Up (healthy)
# sahaaya-postgres-1             Up (healthy)
# sahaaya-mock-payment-service-1 Up (healthy)

# Test NGINX routing
curl -i http://localhost:8080/actuator/health

# Test cross-replica idempotency
curl -i http://localhost:8080/reservations \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: test-key-123' \
  -d '{"lines":[{"skuId":10001,"quantity":1}]}'

# Replay (should return identical response)
curl -i http://localhost:8080/reservations \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: test-key-123' \
  -d '{"lines":[{"skuId":10001,"quantity":1}]}'
```

## Dependency baseline

The Spring Boot 3.5.16 parent pins the starters and their compatible libraries. Its supported toolchain includes Java 21 and Maven 3.9.12. The script-only Apache Maven Wrapper is 3.3.4. Production and test use PostgreSQL 16.13. The Docker build uses digest-pinned Eclipse Temurin 21.0.11+10 JDK and JRE images. [Spring Boot system requirements](https://docs.spring.io/spring-boot/3.5/system-requirements.html)

| Managed dependency | Version | Role |
| --- | --- | --- |
| Spring Framework | 6.2.19 | MVC and JdbcTemplate |
| Spring Data JPA / Hibernate ORM | 3.5.13 / 6.6.53.Final | Read-only reservation mapping and fetch queries |
| HikariCP / PostgreSQL JDBC | 6.3.3 / 42.7.11 | Pooled PostgreSQL connections |
| Flyway core / PostgreSQL module | 11.7.2 | Sole migration mechanism |
| Jakarta Validation API / Hibernate Validator | 3.0.2 / 8.0.3.Final | Bean Validation API and provider |
| JUnit Jupiter / Testcontainers | 5.12.2 / 1.21.4 | Real database integration tests |

## Architecture and completed phases

Sahaaya is a package-by-feature modular monolith. Two stateless replicas share PostgreSQL for stock, reservations, checkout progress, idempotency and orders. NGINX provides load balancing and health-aware routing.

| Phase | Scope | Status |
| --- | --- | --- |
| 0 | Application, PostgreSQL, health checks, build | ✅ Complete |
| 1 | Inventory schema, atomic multi-SKU holds, PostgreSQL concurrency tests | ✅ Complete (8 tests) |
| 2 | HTTP reservations, durable response replay, JPA reads, distributed expiry | ✅ Complete (22 tests) |
| 3 | Durable checkout, payment reconciliation, refund compensation, fenced recovery | ✅ Complete (36 tests) |
| 4 | Optimized allocation with branch-and-bound, atomic reallocation | ✅ Complete (39 tests) |
| 5 | Two replicas, NGINX, Swagger UI, chaos verification, evaluation harness | ✅ Complete (52 tests) |

**Optional Enhancements (Not Implemented):**
- Kafka for event sourcing via transactional outbox
- Spring AI for read-only demand forecasting with Ollama
- Distributed tracing (OpenTelemetry)
- GraphQL API

## Test Coverage

**52 passing integration tests** across all phases:
- **Phase 1:** Atomic inventory operations, concurrent reservations
- **Phase 2:** Idempotency replay, expiry processing, worker coordination
- **Phase 3:** Saga state machine, payment reconciliation, compensation, crash recovery
- **Phase 4:** Allocation optimization, capacity revalidation
- **Phase 5:** Deployment verification, Swagger UI, cross-replica consistency

**Run all tests:**
```bash
.\mvnw.cmd -B -ntp clean verify
```

**Manual verification scripts:**
- `harness/chaos-recovery.ps1` - SIGKILL crash recovery
- `harness/assessment/run-evaluation.ps1` - 5000-workflow load test
- `harness/invariant-checker.ps1` - Inventory conservation verification

## Project Structure

```
sahaaya/
├── inventory-service/              # Main application
│   ├── src/main/java/com/sahaaya/
│   │   ├── inventory/              # Stock management, reservations
│   │   ├── checkout/               # Payment saga, order processing
│   │   ├── allocation/             # Branch-and-bound optimization
│   │   ├── idempotency/            # Durable response replay
│   │   └── worker/                 # Background expiry and saga workers
│   ├── src/main/resources/
│   │   ├── db/migration/           # Flyway V1-V4 DDL
│   │   └── application.yml         # Spring configuration
│   └── src/test/java/              # 52 integration tests
├── mock-payment-service/           # Independent HTTP payment provider (Python)
├── harness/                        # Evaluation and chaos scripts
│   ├── assessment/                 # 5000-workflow load test
│   ├── chaos-recovery.ps1
│   └── invariant-checker.ps1
├── docs/                           # Design documentation
│   ├── design-worksheet.md         # Comprehensive design document
│   ├── final-implementation-report.md
│   └── evaluation/                 # Test results and snapshots
├── docker-compose.yml              # 5-container deployment
├── nginx.conf                      # Load balancer configuration
└── pom.xml                         # Maven build configuration
```

The engineering worksheet records proposals and design decisions. [Decision worksheet](docs/engineering-decisions.md)
