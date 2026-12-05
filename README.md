# Sahaaya — Intelligent, Fault-Tolerant Omnichannel Fulfilment Engine

## Project overview

Sahaaya coordinates inventory shared by retail warehouses and physical stores during flash sales. It holds an entire cart, resolves payment, and assigns inventory to fulfilment locations. A customer can retry an interrupted request and recover its original result.

## Business problem

Thousands of shoppers can compete for the last unit while store staff need stock for walk-in customers. An abandoned cart can tie up scarce goods. A lost payment response can make a paid order look unpaid. Retrying on another application server after a crash must preserve both the customer's payment and the retailer's stock. Shipping each item from its nearest location can also turn one order into several parcels.

## Real-world demonstration scenario

The assessment simulates a sudden surge in demand for essential goods across five warehouses and 200 registered stores. Stores protect part of their inventory for local shoppers. Product identity, prices, stock positions and allocation rules are modelled as general-purpose retail data. This is a local assessment deployment.

## Solution overview

A reservation grants temporary ownership of exact SKU and node quantities. Checkout takes over that ownership before the hold expires. Independent workers resolve payment, choose fulfilment locations and atomically record the sale. Both application replicas use the same durable records.

## Business problem to engineering solution

| Retail problem | Engineering response |
|---|---|
| Two buyers request the last unit | PostgreSQL transactions lock stock positions in SKU and node order. |
| A cart is abandoned | A worker expires five-minute holds and returns stock to its original positions. |
| A client resends a request | An operation-scoped key and canonical payload fingerprint identify the original response. |
| A payment reply is lost | A worker looks up the original charge key and keeps the stock reserved during uncertainty. |
| A payment is declined | The saga releases the exact hold and commits the decline. A terminal fulfilment rejection after payment requires a confirmed refund before release. |
| Several locations can fill a cart | Quantity-aware branch-and-bound evaluates feasible node combinations. |
| Split shipments increase handling | Shipment count takes priority over total distance. |
| A store needs stock for walk-ins | Database constraints protect the safety-stock floor. |
| An application server crashes | The surviving replica can reclaim an expired lease. Fencing prevents stale updates. |
| Staff need to explain a shipment | The order stores the allocation decision made at confirmation. |
| Application metrics alone cannot establish correctness | The harness reconciles PostgreSQL inventory and orders with independent provider receipts. |

## Core capabilities

Multi-SKU holds are atomic. Checkout uses catalogue prices in INR minor units and validates destination coordinates at microdegree precision. Read APIs expose current reservation eligibility, durable order status and the historical allocation explanation.

## Component architecture

```mermaid
flowchart LR
  C[Client / Swagger UI / assessment harness] --> N[NGINX]
  N --> A[Spring Boot replica 1]
  N --> B[Spring Boot replica 2]
  M[Modules in each replica: inventory, reservations, checkout saga, allocation, recovery, idempotency]
  M -.-> A
  M -.-> B
  A --> PG[(Shared PostgreSQL)]
  B --> PG
  A --> P[HTTP payment provider]
  B --> P
  P --> S[(Provider SQLite)]
```

## End-to-end checkout

```mermaid
sequenceDiagram
  participant C as Client through NGINX
  participant A as API replica
  participant D as PostgreSQL
  participant W as Worker on either replica
  participant P as Payment provider
  C->>A: POST /reservations with key
  A->>D: Claim key, lock stock, hold cart and store reply in one transaction
  A-->>C: 201 after commit
  C->>A: POST /checkout with checkout key
  A->>D: Lock held reservation, commit order, saga, charge and refund keys
  W->>D: Claim due saga and commit lease
  W->>P: Charge using persisted key, outside transaction
  alt Outcome unknown
    W->>D: Record uncertainty and next attempt
    W->>P: Reconcile original operation
  end
  alt Paid
    W->>D: Persist paid state, read capacity snapshot
    W->>W: Plan allocation
    W->>D: Fence, revalidate, sell stock, store order lines, trace and terminal reply atomically
  else Declined
    W->>D: Release owned stock and commit terminal decline
  end
  A-->>C: Stored terminal reply or retryable 503 while pending
```

## Database relationships

```mermaid
erDiagram
  SKU ||--o{ INVENTORY : stocks
  FULFILMENT_NODE ||--o{ INVENTORY : holds
  INVENTORY ||--o{ RESERVATION_LINE : provisionally_allocates
  RESERVATION ||--|{ RESERVATION_LINE : owns
  RESERVATION ||--o| CUSTOMER_ORDER : produces
  CUSTOMER_ORDER ||--o| CHECKOUT_SAGA : shares_identity
  CUSTOMER_ORDER ||--o{ ORDER_LINE : fulfils
  INVENTORY ||--o{ ORDER_LINE : supplies
  CHECKOUT_SAGA o|--o| IDEMPOTENCY_RECORD : links_checkout
```

The saga stores the payment intent and provider keys. The order stores its allocation trace. Provider receipts are in a separate SQLite database.

## Architecture and engineering decisions

JDBC issues guarded writes and explicit row locks under READ COMMITTED. JPA handles reservation and order reads through the same data source and transaction manager. Reservation creation and its idempotent result commit together. Checkout spans several short transactions because the provider commits independently. A terminal checkout locks its idempotency record, saga, reservation, order and then inventory positions. Mutable state stays in PostgreSQL. [Engineering notes](docs/engineering-decisions.md)

## Technology stack

Java 21, Spring Boot 3.5.16, Spring Data JPA, Spring JDBC, PostgreSQL 16.13, Flyway, Maven Wrapper, Testcontainers, JUnit, NGINX, Docker Compose, Springdoc 2.8.15, Python and aiohttp.

## Docker Compose startup

From the repository root, with Docker, Compose and Java 21 available:

```powershell
docker compose config --quiet
docker compose up --build -d --wait
docker compose ps
.\mvnw.cmd -B -ntp clean verify
```

NGINX listens on loopback port 8080. PostgreSQL defaults to loopback port 15432. The provider is internal. Compose preserves the database and provider volumes across restarts.

## Swagger UI and API walkthrough

Open [Swagger UI](http://localhost:8080/swagger-ui/index.html) or the [OpenAPI JSON](http://localhost:8080/v3/api-docs). With a seeded assessment catalogue:

1. POST `/reservations` with `Idempotency-Key` and `{"lines":[{"skuId":10001,"quantity":1}]}`. A successful hold returns 201 and a reservation ID.
2. GET `/reservations/{id}` for current eligibility. A hold past its deadline may still await release.
3. POST `/checkout` with a new key and `{"reservationId":"<returned UUID>","destination":{"latitude":12.9716,"longitude":77.5946}}`. Retry a pending 503 with the original key and payload. A confirmed order returns 201 and a Location. A definitive decline returns 402.
4. GET `/orders/{id}` and `/orders/{id}/allocation/explanation`. The latter returns 409 until a decision exists and 404 for an unknown order.

## Assessment dataset and harness execution

The insert-only fixture requires a fresh, dedicated Compose project. It registers 50 SKUs, five warehouses and 200 stores. All five warehouses and 125 stores contain inventory across 347 SKU-node positions. Of 1,200 initial units, 25 are protected and 1,175 can be reserved online.

```powershell
python -m pip install -r harness/assessment/requirements.txt
$env:COMPOSE_PROJECT_NAME = 'sahaaya-release-eval-' + (Get-Date -Format yyyyMMddHHmmss)
$env:APP_PORT = '18086'         # choose a free loopback port
$env:POSTGRES_HOST_PORT = '15436'
docker compose up --build -d --wait
.\harness\assessment\run-full-assessment.ps1 -Chaos
```

The runner sends checkout immediately after a successful reservation. It captures a database snapshot, uses fresh keys, kills one isolated replica while checkout is active, checks inventory six minutes later, replays a random sample and verifies durable effects. For the separate checkout contention test, start another empty project on free ports and run `python harness/assessment/checkout_burst.py`. The burst uses 5,000 distinct checkout keys against 50 real held reservations. Leave both project volumes intact to inspect the evidence.

## Actual verification results

The clean Maven verification passed 52 integration tests. The release report records workload, crash and replay measurements. [Release report](docs/final-implementation-report.md)

## Allocation benchmark

Across 254 orders the nearest-node greedy plan split 240 orders and the optimizer split 137, a 42.92% relative reduction. Total shipments fell from 650 to 398. Two searches reached the budget. Feasibility failures were zero. The independent small-instance oracle checked optimality claims. Mean optimizer time was 404.4 μs on this release run. Timing depends on the host.

## Consistency guarantees and failure handling

For each position, initial stock equals available plus reserved plus sold. Available includes protected safety stock. Only HELD and CHECKOUT_IN_PROGRESS reservations contribute to reserved quantities. Historical reservation lines remain after release. During finalization, the optimizer may use free stock above the floor plus this reservation's own hold. If capacity changes before the final transaction, checkout can use its feasible provisional plan. A transient confirmation failure rolls back every movement. Uncertain charges and refunds remain recoverable.

## Known limitations

Local replicas share one PostgreSQL instance, proxy and payment provider. Straight-line distances approximate shipping cost. Bounded search can return a feasible incumbent without proving global optimality. Idempotency keys have operation-wide scope and indefinite retention. API identifiers confer no authorization. The mock uses simulated payments. Kafka and Spring AI are deferred.

## Next-week improvements

Add tenant-scoped authorization, measure sustained throughput on representative infrastructure, and define operational handling for prolonged provider uncertainty. Retention policy needs an explicit replay horizon.

## Repository structure

| Path | Contents |
|---|---|
| `inventory-service/src/main` | Application, configuration and Flyway migrations |
| `inventory-service/src/test` | Integration suites and independent assertions |
| `harness/mock-payment-service` | HTTP provider and durable receipts |
| `harness/assessment` | Dataset, workload, chaos and invariant checks |
| `harness/allocation-benchmark` | Greedy comparison and small-instance oracle |
| `docs/evaluation` | Measured run evidence |
| `docs/final-implementation-report.md` | Release status and limitations |
