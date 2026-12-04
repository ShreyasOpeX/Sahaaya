# Sahaaya

Sahaaya is a general-purpose retail inventory reservation and fulfilment engine. Its demonstration scenario is the responsible distribution of essential goods during demand surges.

**Phase 3** adds durable checkout and payment reconciliation to the reservation engine. Compose runs the application, PostgreSQL and an independent mock payment provider. Flyway manages V1 through V3.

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

## Architecture and proposed phases

Keep the application a package-by-feature modular monolith. Two future stateless replicas will share PostgreSQL for stock, reservations, checkout progress, idempotency and orders. Kafka will distribute committed events asynchronously through an outbox. Optional Spring AI tools will read grounded operational data. Reservation and checkout must continue when either integration is unavailable.

| Phase | Scope |
| --- | --- |
| 0 | Application, PostgreSQL, health checks, build and review worksheet |
| 1 | Inventory schema, atomic multi-SKU holds, deterministic provisional allocation and PostgreSQL concurrency tests |
| 2 | HTTP reservations, durable response replay, JPA reads and distributed expiry processing |
| 3 | Durable checkout, payment reconciliation, refund compensation and fenced workflow recovery |
| 4 / 5 | Optimized allocation and two-replica chaos verification |
| Evaluation and integrations | Two replicas, NGINX, outbox and Kafka in KRaft mode, k6, invariant checks and optional read-only Spring AI with Ollama |

The engineering worksheet records proposals and outstanding decisions. The harness brief describes future evaluation responsibilities. [Decision worksheet](docs/engineering-decisions.md) · [Harness brief](harness/README.md)
