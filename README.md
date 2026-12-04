# Sahaaya

Sahaaya is a general-purpose retail inventory reservation and fulfilment engine. Its demonstration scenario is the responsible distribution of essential goods during demand surges.

**Phase 1** provides an internal inventory reservation service backed by PostgreSQL 16. Flyway V1 creates the catalogue, fulfilment nodes, inventory positions, reservation headers and node-specific holds. The local stack runs one application instance and exposes Actuator health. Database integration tests provision their own inventory.

## Reserve inventory internally

`ReservationService.reserve` accepts 1–100 cart lines with positive SKU IDs and integer quantities. Duplicate SKUs share a limit of 2,147,483,647 units per SKU per cart. A call locks the pre-provisioned positions in SKU and node order, preserves each node's safety stock, and commits the entire basket or rolls it back. The result contains a UUID, database timestamps five minutes apart and the exact quantities held at each node. `ReservationRepository.find` reads that result by UUID.

Each invocation starts a new logical reservation. Callers must treat an ambiguous commit as unresolved. HTTP writes, replay protection and automatic release at expiry belong to Phase 2. Until then a committed HELD reservation retains its inventory beyond the recorded deadline. Phase 4 will optimize the initial feasible allocation. [Schema and engineering decisions](docs/engineering-decisions.md)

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

On Windows PowerShell use `curl.exe`. Each healthy endpoint returns HTTP 200 with a JSON `status` of `UP`. Liveness reports process availability. Readiness also checks the database. HTTP exposure is limited to health, with component details hidden. Compose waits for PostgreSQL to accept connections before starting the app. Stop with `docker compose down` to retain the database volume.

## Build and verify

Point `JAVA_HOME` at a JDK 21 installation and start Docker. Run `sh mvnw verify` on Unix or `.\mvnw.cmd verify` in PowerShell. The wrapper downloads Maven on first use. Failsafe runs the JUnit integration tests after packaging, launches a disposable PostgreSQL instance on a dynamic port and exercises the real HTTP server. Test datasource settings come from the container. Results are under `inventory-service/target/failsafe-reports/`.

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
| Later | Idempotent HTTP reservations and expiry, then checkout, reconciliation, optimized allocation and crash recovery |
| Evaluation and integrations | Two replicas, NGINX, payment simulator, outbox and Kafka in KRaft mode, k6, invariant checks and optional read-only Spring AI with Ollama |

The engineering worksheet records proposals and outstanding decisions. The harness brief describes future evaluation responsibilities. [Decision worksheet](docs/engineering-decisions.md) · [Harness brief](harness/README.md)
