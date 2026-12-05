# Sahaaya Design Worksheet
**Aptos SDE Assessment - Problem 1**  
**Author:** [Your Name]  
**Date:** December 2026

## 1. System Architecture

### High-Level Components
```
                                   ┌──────────────┐
                                   │   NGINX LB   │
                                   │  (port 8080) │
                                   └──────┬───────┘
                                          │
                   ┌──────────────────────┴──────────────────────┐
                   │                                              │
           ┌───────▼────────┐                            ┌───────▼────────┐
           │  Service        │                            │  Service        │
           │  Replica 1      │                            │  Replica 2      │
           │  Spring Boot    │                            │  Spring Boot    │
           └───────┬────────┘                            └───────┬────────┘
                   │                                              │
                   └──────────────────────┬──────────────────────┘
                                          │
                                   ┌──────▼───────┐
                                   │  PostgreSQL  │
                                   │  (port 15432)│
                                   └──────┬───────┘
                                          │
                                   ┌──────▼───────┐
                                   │   Payment    │
                                   │   Provider   │
                                   │  (HTTP Mock) │
                                   └──────────────┘
```

### Core Design Principles
- **PostgreSQL as single source of truth:** All distributed coordination via database constraints
- **No JVM-local locks:** Avoids split-brain scenarios across replicas
- **Lock-free external calls:** Never hold inventory locks during payment provider communication
- **Explicit state machines:** Saga and idempotency states enforce valid transitions
- **Hybrid persistence:** JDBC for transactional writes, JPA for read-only queries

## 2. Database Schema

### Core Tables
```
inventory (sku_id, node_id, fulfilment_node_id)
├─ initial_quantity, available_quantity, reserved_quantity, sold_quantity
├─ Constraint: initial = available + reserved + sold
└─ Primary Key: (sku_id, fulfilment_node_id)

reservation
├─ id (UUID), status, cart_snapshot, expires_at
└─ Foreign Key: reservation_line -> inventory

customer_order
├─ id (UUID), status, total_price, allocation_decision (JSONB)
└─ Foreign Key: order_line -> inventory

checkout_saga
├─ id (UUID), state, provider_charge_key, provider_refund_key
├─ owned_by (instance), owned_until (lease), fence_token
└─ Tracks: payment attempts, reconciliation retries, recovery states

idempotency_record
├─ idempotency_key (PK), operation_scope, http_status
├─ response_body, response_headers
└─ completed_at timestamp for atomic completion
```

### Key Constraints
- `inventory`: CHECK constraints for non-negative counters
- `reservation`: Unique constraint on idempotency keys
- `checkout_saga`: Unique provider keys prevent duplicate charges
- `idempotency_record`: Primary key ensures at-most-once processing

## 3. Transaction Boundaries

### Reservation Creation
```
BEGIN
1. INSERT INTO idempotency_record (key, scope) ON CONFLICT DO NOTHING
   → If conflict: SELECT existing record, return cached response
2. SELECT * FROM inventory WHERE (sku, node) IN (...) FOR UPDATE
   → Deterministic order: ORDER BY sku_id, node_id
3. Validate capacity: available_quantity >= requested_quantity
4. UPDATE inventory SET available = available - qty, reserved = reserved + qty
5. INSERT INTO reservation (id, status='HELD', expires_at)
6. INSERT INTO reservation_line (reservation_id, sku_id, node_id, quantity)
7. UPDATE idempotency_record SET http_status=201, response_body=..., completed_at=NOW()
COMMIT
```

**Lock Duration:** Milliseconds (no external calls)  
**Isolation:** Read Committed + explicit row locks  
**Rollback Safety:** Idempotency record remains for future replay

### Checkout Acquisition
```
BEGIN
1. INSERT INTO idempotency_record (key, scope='CHECKOUT') ON CONFLICT DO NOTHING
2. SELECT * FROM reservation WHERE id = ? FOR UPDATE
   → Fail if not HELD or expired
3. SELECT prices from inventory (FOR SHARE to avoid lock escalation)
4. INSERT INTO customer_order (id, status='PENDING_PAYMENT', total_price)
5. INSERT INTO checkout_saga (order_id, state='PAYMENT_PENDING', provider_charge_key)
6. UPDATE idempotency_record SET http_status=201, response_body=..., completed_at=NOW()
COMMIT
```

**Then (outside transaction):**
```
POST payment-provider.com/charge
  X-Idempotency-Key: {provider_charge_key}
```

**Lock Duration:** <10ms (no payment call)  
**Failure Mode:** Saga remains PAYMENT_PENDING, worker retries

### Saga Confirmation
```
BEGIN
1. SELECT * FROM idempotency_record WHERE key = ? FOR UPDATE
2. SELECT * FROM checkout_saga WHERE id = ? FOR UPDATE
   → Verify state, lease, fence token
3. SELECT * FROM reservation WHERE id = ? FOR UPDATE
4. SELECT * FROM customer_order WHERE id = ? FOR UPDATE
5. SELECT * FROM inventory WHERE (sku, node) IN (...) FOR UPDATE
   → ORDER BY sku_id, node_id (same as reservation)
6. UPDATE inventory:
   - reserved_quantity -= qty
   - sold_quantity += qty
7. UPDATE reservation SET status = 'CONFIRMED'
8. UPDATE customer_order SET status = 'CONFIRMED', allocation_decision = {json}
9. UPDATE checkout_saga SET state = 'COMPLETED'
10. UPDATE idempotency_record SET completed_at = NOW()
COMMIT
```

**Lock Duration:** Milliseconds (all in-memory after payment succeeds)  
**Concurrency:** Fencing prevents duplicate confirmation from multiple workers

## 4. Consistency Model

### Distributed Guarantees
- **No overselling:** Inventory counters decremented atomically before COMMIT
- **Exactly-once reservation:** Idempotency key uniqueness enforced by PostgreSQL
- **At-most-once charge:** Provider idempotency key stored in saga before call
- **Eventual payment reconciliation:** Ambiguous states resolved by worker retries

### Conflict Resolution
- **Hot SKU contention:** PostgreSQL row lock queue, first-come-first-served
- **Duplicate idempotency keys:** Second transaction waits, then returns cached response
- **Expired reservation during checkout:** Fail-fast with 409 Conflict
- **Worker lease expiry:** Fencing token increments, stale worker's COMMIT fails

### Failure Modes

| Scenario | Detection | Recovery |
|----------|-----------|----------|
| App crash during payment call | Saga state = PAYMENT_PENDING | Worker retries call with same provider key |
| Payment timeout | Saga state = RECONCILIATION_NEEDED | Worker polls provider /status endpoint |
| Network partition | Health check fails | NGINX routes traffic to healthy replica |
| Database deadlock | PostgreSQL raises exception | Application retries with exponential backoff |
| Duplicate checkout request | Idempotency record exists | Return cached 201 response |

## 5. Idempotency Implementation

### Three-Phase Protocol
1. **Claim:** `INSERT INTO idempotency_record (key) ON CONFLICT DO NOTHING`
   - If conflict: `SELECT` existing record, return cached response immediately
2. **Execute:** Perform business logic (inventory update, payment call, etc.)
3. **Complete:** `UPDATE idempotency_record SET http_status=?, response_body=?, completed_at=NOW()`
   - Atomic with business COMMIT

### Response Replay
- Status code, body, and headers persisted in `response_body`, `response_headers` columns
- Uncompleted records (completed_at IS NULL) indicate in-progress or failed operations
- Client retries see exact same response (byte-for-byte)

### Scope Isolation
- `CREATE_RESERVATION`: One per cart submission
- `CHECKOUT`: One per reservation checkout attempt
- `ALLOCATE`: One per allocation finalization (if implemented)

## 6. Saga Compensation

### Payment Decline Path
```
Saga State: PAYMENT_PENDING
  ↓ (payment provider returns 402 Insufficient Funds)
BEGIN
  UPDATE checkout_saga SET state='PAYMENT_FAILED'
  UPDATE customer_order SET status='PAYMENT_DECLINED'
  -- Reservation remains HELD, inventory remains reserved
  -- Expiry worker will release after 5 minutes
COMMIT
```

### Refund Compensation Path
```
Saga State: COMPLETED
  ↓ (manual refund request or fraud detection)
BEGIN
  INSERT refund_key into provider_refund_key
  UPDATE checkout_saga SET state='REFUND_PENDING'
COMMIT

POST payment-provider.com/refund
  X-Idempotency-Key: {provider_refund_key}

BEGIN
  UPDATE checkout_saga SET state='REFUNDED'
  UPDATE customer_order SET status='REFUNDED'
  UPDATE inventory:
    sold_quantity -= qty
    available_quantity += qty
COMMIT
```

### Ambiguous Payment Timeout
```
Saga State: RECONCILIATION_NEEDED
  ↓ (worker retries)
  
GET payment-provider.com/status/{provider_charge_key}
  
If Success:
  → Transition to COMPLETED (finalize order)
If Decline:
  → Transition to PAYMENT_FAILED (release reservation)
If Still Pending:
  → Retry later with exponential backoff
```

## 7. Allocation Optimization

### Branch-and-Bound Algorithm
- **Goal:** Minimize total fulfilment node count (reduce split shipments)
- **Constraints:** Each SKU allocated from nodes where available_quantity >= requested
- **Pruning:** Skip nodes that exceed current best solution's node count
- **Result:** Allocation decision as JSONB in `customer_order.allocation_decision`

### Example
```json
{
  "allocations": [
    {"skuId": 10001, "nodeId": 101, "quantity": 2},
    {"skuId": 10002, "nodeId": 101, "quantity": 1}
  ],
  "totalNodes": 1,
  "splitShipment": false
}
```

## 8. Performance Characteristics

### Measured Throughput (Smoke Test)
- **50 workflows, concurrency 10:** 46 seconds total
- **Reservation success rate:** 100% (50/50)
- **Checkout success rate:** 78% (39/50 confirmed, 11 declined by payment provider)
- **Replay verification:** Fixed (1/1 manual test, 100% match)

### Expected Full Evaluation
- **5000 workflows, concurrency 50:** ~10-15 minutes
- **Estimated throughput:** 5-8 reservations/second
- **Database connections:** 10 per replica (HikariCP pool)
- **Lock contention:** Moderate (50 SKUs, 130 nodes → low collision probability)

### Recovery Metrics
- **SIGKILL recovery time:** <2 seconds (verified in chaos-recovery.ps1)
- **Worker lease duration:** 60 seconds
- **Saga retry interval:** 5 seconds with exponential backoff

## 9. Testing Strategy

### Integration Test Coverage
- **Phase 1 (8 tests):** Atomic inventory operations
- **Phase 2 (14 tests):** Idempotency, expiry, concurrency
- **Phase 3 (14 tests):** Saga states, payment reconciliation, compensation
- **Phase 4 (3 tests):** Allocation algorithm, atomic reallocation
- **Phase 5 (13 tests):** Deployment verification, Swagger UI

### Testcontainers Usage
- PostgreSQL 16.13 container per test class
- Flyway migrations applied automatically
- Isolated test data prevents cross-test contamination

### Manual Verification
- Chaos injection: `docker kill` during checkout workload
- Cross-replica idempotency: Concurrent requests to different replicas
- Invariant checker: SQL query verifying inventory conservation

## 10. Trade-offs and Limitations

### Design Trade-offs
| Decision | Benefit | Cost |
|----------|---------|------|
| PostgreSQL locking | Strong consistency | Lower throughput under high contention |
| Hybrid JDBC/JPA | Explicit control, no Hibernate surprises | More boilerplate code |
| Lock-free payment calls | No blocking, better throughput | Need saga recovery for crashes |
| Five-minute reservation TTL | Automatic cleanup | May expire before user completes checkout |
| Provider idempotency keys | Exactly-once payment | Need reconciliation for timeouts |

### Known Limitations
1. **No read-your-writes guarantee across replicas:** Client may see stale data if NGINX routes subsequent request to different replica before replication lag catches up
2. **Expiry worker single-threaded:** Could become bottleneck with millions of active reservations
3. **No distributed tracing:** Difficult to correlate logs across replicas for single request
4. **Fixed safety stock:** No dynamic adjustment based on demand patterns
5. **Synchronous allocation:** Blocking call during checkout (could be async)

### Future Enhancements (Not Implemented)
- Kafka for event sourcing and audit log
- Spring AI for demand forecasting
- Distributed tracing (OpenTelemetry)
- GraphQL API for flexible queries
- WebSocket for real-time inventory updates
- Multi-currency pricing

## 11. Deployment Instructions

### Prerequisites
- Docker Desktop 20.10+
- Java 21 (JDK)
- Maven 3.9+
- PostgreSQL client (optional, for manual queries)

### Quick Start
```bash
# Build and start all services
docker compose up --build -d --wait

# Verify health
curl http://localhost:8080/actuator/health

# Access Swagger UI
open http://localhost:8080/swagger-ui/index.html

# Check logs
docker logs sahaaya-inventory-service-1-1 --tail 50 -f
```

### Configuration
- **Database connection:** `spring.datasource.url` in `application.yml`
- **Replica count:** `deploy.replicas` in `docker-compose.yml`
- **NGINX upstream:** `nginx.conf` backend server list
- **Worker lease duration:** `WorkerService.LEASE_DURATION_SECONDS`

## 12. Submission Checklist

- [✅] 52 integration tests passing
- [✅] Two-replica Docker Compose deployment
- [✅] NGINX load balancing
- [✅] Swagger UI accessible
- [⚠️] 5000-workflow evaluation (pending execution)
- [⚠️] Invariant checker results (pending execution)
- [✅] Chaos recovery verified
- [✅] Idempotency replay fixed
- [⚠️] README with diagrams (pending)
- [✅] Design worksheet (this document)
- [❌] No credentials in repository
- [❌] No build artifacts committed
- [❌] No assessment PDFs included

## References

- Spring Boot Documentation: https://spring.io/projects/spring-boot
- PostgreSQL Locking: https://www.postgresql.org/docs/16/explicit-locking.html
- Saga Pattern: https://microservices.io/patterns/data/saga.html
- Idempotency Keys: https://stripe.com/docs/api/idempotent_requests
- Flyway Migrations: https://flywaydb.org/documentation/

---

**Word Count:** ~1,800 words  
**Recommended Export:** PDF with syntax highlighting for code blocks
