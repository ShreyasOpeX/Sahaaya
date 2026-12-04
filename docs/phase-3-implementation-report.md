# Phase 3 implementation report

**Branch** `feature/checkout-saga` · **Committed baseline** `423a0caac7e31f053401575bcc89c6247e616fe6`. Inspection found the complete Phase 2 merge and a clean tree before implementation. All review changes are unstaged. No Git mutations were performed.

Checkout now acquires a held reservation, snapshots its payable amount and hands the payment operation to a durable worker. The client can lose its connection at any point and retry the same request. Definitive payment leads to an atomic inventory sale or release. An ambiguous charge or refund retains its original stock ownership until a receipt establishes the outcome.

## Contracts and implementation decisions

POST /checkout requires Idempotency-Key and a reservation UUID with a latitude/longitude destination. The successful 201 links to GET /orders/{id}. Its DTO includes order and reservation identities, order and payment state, exact integer amount, INR, destination, distinct shipment count and priced position-level lines. A declined payment returns 402 and a completed refund returns 409 FULFILMENT_COMPENSATED. Exact bytes and headers are saved with the terminal transaction. A same-key request with a different fingerprint returns 409. A matching pending request waits outside the business transaction and may receive 503 with Retry-After, order ID and a polling location. GET returns the current durable state through a fetch join over immutable view and line mappings.

The fingerprint includes the reservation UUID and normalized coordinates in signed microdegrees. Catalogue prices default to 100 paise for existing rows. Acquisition multiplies in PostgreSQL numeric and checks the result fits a Java long. Pricing and destination are immutable for that order. JPA and JDBC retain the shared Phase 2 transaction manager. No Maven dependency changed. The provider uses the Python 3.12.10 standard library and SQLite.

The client's charge and refund UUIDs are persisted before HTTP. The provider accepts POST/GET at /charges/{key} and /refunds/{key}. Matching POST repeats the original receipt. A fresh refund must reference an existing paid charge of the same amount and currency. SQLite serializes the validation and write and enforces a single refund per original charge. The provider has its own volume and no published host port. See the [public and provider API contracts](../README.md#checkout-and-order-api).

## Workflow and ownership

| Prior saga state | Result | Next state and effect |
| --- | --- | --- |
| PAYMENT_PENDING or PAYMENT_UNKNOWN | Authoritative paid receipt | PAYMENT_PAID, preserve stock and receipt |
| PAYMENT_PENDING or PAYMENT_UNKNOWN | Decline | PAYMENT_DECLINED, release all held lines, order declined, complete response |
| PAYMENT_PENDING or PAYMENT_UNKNOWN | Unresolved | PAYMENT_UNKNOWN, retain ownership and schedule lookup |
| PAYMENT_PAID | Feasible provisional plan | CONFIRMED, sell owned lines, save priced order lines and 201 |
| PAYMENT_PAID | Terminal fulfilment rejection | REFUND_PENDING, retain stock and initiate full refund |
| REFUND_PENDING or REFUND_UNKNOWN | Missing definitive receipt | REFUND_UNKNOWN, retain stock and reconcile |
| REFUND_PENDING or REFUND_UNKNOWN | Refunded receipt | COMPENSATED, release stock and complete failure response |
| Any recoverable state | Local transaction failure | Roll back and retry the same durable step after backoff |

HELD is eligible only before its deadline. EXPIRED means the ordinary expiry transaction released its units. CHECKOUT_IN_PROGRESS owns the units across payment and refund recovery. CONFIRMED transferred the units to sold. RELEASED returned them after a decline or compensation. The order stays PENDING until one of its three terminal states. Payment status is generated from saga state and constrained receipt fields.

Admission locks the key then reservation before creating new order and saga rows. A terminal worker locks key, saga, reservation, order, then ascending inventory positions. Lease claims lock a single due saga. Every result is conditioned on the expected state, fence, worker and lease deadline. HTTP and client polling run outside lock-holding transactions. An interrupted provider call reuses its persisted key. A lost finalization rolls back all position and order changes. A lost terminal HTTP reply replays from PostgreSQL. The worksheet covers all seven crash windows, retries, and recovery decisions. [Engineering decisions](engineering-decisions.md#checkout-uncertain-payment-and-restart)

## V3 and critical SQL

V3 adds customer_order, checkout_saga, order_line and the order_summary read view. The saga doubles as the durable payment intent. Unique reservation references and a composite foreign key tie the saga to its own order. A deferred saga foreign key and scope check allow a committed CHECKOUT claim to identify its recoverable work while preserving the original reservation claim semantics. The partial due index excludes terminal states. [Complete V3 schema and constraints](../inventory-service/src/main/resources/db/migration/V3__checkout_saga_and_payments.sql)

**Acquisition.** The service first attempts the CHECKOUT key insert with ON CONFLICT DO NOTHING, then reads reservation status FOR UPDATE. Database time is sampled after the lock wait. These are the pricing and guarded ownership statements from the acquisition path.

```sql
SELECT sum(l.quantity::numeric*s.price_minor_units) AS total,
       jsonb_object_agg(l.sku_id::text,s.price_minor_units)::text AS prices
FROM reservation_line l JOIN sku s ON s.id=l.sku_id WHERE l.reservation_id=?;

UPDATE reservation SET status='CHECKOUT_IN_PROGRESS'
WHERE id=? AND status='HELD' AND expires_at > clock_timestamp();

INSERT INTO customer_order(id,reservation_id,status,total_amount_minor_units,currency,latitude,longitude)
VALUES (?,?,'PENDING',?,'INR',?,?);

INSERT INTO checkout_saga(id,reservation_id,state,price_by_sku,charge_key,refund_key)
VALUES (?,?,'PAYMENT_PENDING',?::jsonb,?,?);
```

**Worker lease and fence**

```sql
WITH candidate AS (
    SELECT id FROM checkout_saga WHERE state IN
        ('PAYMENT_PENDING','PAYMENT_UNKNOWN','PAYMENT_PAID','REFUND_PENDING','REFUND_UNKNOWN')
      AND next_attempt_at <= statement_timestamp()
      AND (lease_until IS NULL OR lease_until <= statement_timestamp())
    ORDER BY next_attempt_at,id LIMIT 1 FOR UPDATE SKIP LOCKED
), claimed AS (
    UPDATE checkout_saga s SET lease_owner=?, lease_until=clock_timestamp()+?*interval '1 ms',
        fence=fence+1, updated_at=clock_timestamp()
    FROM candidate WHERE s.id=candidate.id RETURNING s.*
)
SELECT c.*, o.total_amount_minor_units, o.currency, o.latitude, o.longitude
FROM claimed c JOIN customer_order o ON o.id=c.id;

SELECT id FROM checkout_saga WHERE id=? AND state=? AND lease_owner=? AND fence=?
    AND lease_until > clock_timestamp() FOR UPDATE;

UPDATE checkout_saga SET state=?,charge_reference=coalesce(?,charge_reference),
    refund_reference=coalesce(?,refund_reference),last_error=?,
    retry_count=CASE WHEN ? THEN least(retry_count,2147483646)+1 ELSE 0 END,
    next_attempt_at=clock_timestamp()+?*interval '1 ms', updated_at=clock_timestamp(),
    lease_owner=NULL, lease_until=NULL
WHERE id=? AND state=? AND lease_owner=? AND fence=? AND lease_until > clock_timestamp();
```

**Owned inventory and order lines**

```sql
SELECT l.sku_id,l.node_id,l.quantity,(s.price_by_sku->>l.sku_id::text)::bigint AS price
FROM checkout_saga s JOIN reservation_line l USING(reservation_id)
JOIN inventory i USING(sku_id,node_id) WHERE s.id=?
ORDER BY i.sku_id,i.node_id FOR UPDATE OF i;

UPDATE inventory SET reserved_quantity=reserved_quantity-?, sold_quantity=sold_quantity+?
WHERE sku_id=? AND node_id=? AND ?>0 AND reserved_quantity>=?;

INSERT INTO order_line(order_id,sku_id,node_id,quantity,unit_price_minor_units) VALUES (?,?,?,?,?);

UPDATE inventory SET reserved_quantity=reserved_quantity-?,available_quantity=available_quantity+?
WHERE sku_id=? AND node_id=? AND ?>0 AND reserved_quantity>=?;
```

## Verification

The live Compose run submitted 36 isolated one-unit checkouts. The provider's operation-key buckets produced 24 immediate successes, 11 immediate declines and one ambiguous successful charge. The ambiguous order required an additional fenced processing step before confirmation. Every terminal replay matched status, body bytes, content type and Location, and GET agreed with the independent provider record. The final position reconciled to 200 initial, 175 available, zero reserved and 25 sold. Cleanup removed the uniquely tagged SKU, node, position, its reservations, orders, keys, sagas and 36 fixture charge records. Live data used the normal distribution. Automated tests forced both ambiguous outcomes and refund compensation.

The Java 21 Maven wrapper command `.\mvnw.cmd -B -ntp clean verify` passed **49 tests, zero failures, zero errors and zero skips** in 2 min 39 s. The total includes all 35 prior tests and 14 checkout/provider tests. In the 24-caller concurrent HTTP test, 24 returned terminal 201 and zero returned pending 503. The test observed one order, one saga and one paid SQLite operation. With the worker controlled and the wait set to zero, HTTP tests separately observed the retryable 503 and followed the same key to completion.

The PostgreSQL failure trigger observed an earlier position move to sold before raising SQLSTATE 40001. The transaction restored the prior counters and left no order lines. A retry confirmed the order using the existing paid receipt. In the refund-timeout test the provider had one effective refund while the business database still retained ownership. Six competing processors subsequently completed one compensation. Restart verification read and replayed both original provider receipts and rejected conflicting retries.

Compose configuration validated and `docker compose up --build -d --wait` succeeded. All three services were healthy, including the internal provider. Application readiness returned HTTP 200 UP. V1, V2 and V3 were successful with checksums 835173908, 177337365 and 643633132. PostgreSQL retained the original volume and cluster identifier 7715330244145782822. Hibernate validated the mapped schema at startup. Read-only Git inspection found no V1/V2 diff and no staged paths.

The suites exercise A/B/S through a priced multi-node confirmation and fresh JPA GET, C/D/E/Q through decline, ambiguous charge and expiry, F/G/H through concurrent keys and conflict, I/J through deadline and expiry competition, K/O through a PostgreSQL serialization failure raised only after an earlier sale, L/M/V through a test-only allocation rejection and delayed committed refund, N/R/U through expired leases and repeated external calls, P through exact response comparisons, T through restarting the independent provider, and W through input and amount validation. Independent SQL reconciles active ownership and confirmed sales under the zero-initial-sold test fixture. Tests query SQLite separately for effective operations and enforce refund amount and charge identity.

During verification Docker reassigned the provider's host port on restart. The durability test now reads the current binding and verifies the original receipts over HTTP. The expiry race assertion also permits a worker to skip a momentarily locked header and process it on the next attempt.

## Trade-offs and deferred work

Keys and receipts are retained indefinitely and scoped globally within each assessment operation. The saga favors durable stock retention during an outage. Bounded backoff limits retry frequency, while persistent integrity or provider conflicts need operator investigation. The mock models one provider and full refunds. The deterministic hash distribution describes expected frequencies across many UUIDs. Phase 4 must optimize node selection while preserving owned quantities and the frozen payable amount. Phase 5 must exercise kill-and-recover behavior across two live application instances.

## Repository tree

```text
.dockerignore
.env.example
.gitattributes
.gitignore
.mvn
  wrapper
    maven-wrapper.properties
Dockerfile
README.md
docker-compose.yml
docs
  engineering-decisions.md
  phase-2-implementation-report.md
  phase-3-implementation-report.md
harness
  README.md
  mock-payment-service
    Dockerfile
    provider.py
inventory-service
  pom.xml
  src
    main
      java
        com
          sahaaya
            SahaayaApplication.java
            checkout
              CheckoutAcquisition.java
              CheckoutAdvice.java
              CheckoutController.java
              CheckoutKeys.java
              CheckoutRequest.java
              CheckoutResponses.java
              saga
                CheckoutProcessor.java
                CheckoutWorker.java
                OwnedStock.java
                ProvisionalAllocation.java
                SagaLeases.java
                SagaTransitions.java
                SagaWork.java
            config
              PersistenceConfiguration.java
            idempotency
              HttpIdempotency.java
              IdempotencyRepository.java
              StoredResponse.java
            inventory
              FulfilmentNode.java
              InventoryPosition.java
              InventoryRepository.java
              Sku.java
            order
              OrderDetails.java
              OrderLineView.java
              OrderReader.java
              OrderView.java
            payment
              PaymentClient.java
            reservation
              IdempotentReservationService.java
              RequestedCartLine.java
              Reservation.java
              ReservationException.java
              ReservationRepository.java
              ReservationResult.java
              ReservationService.java
              ReservedInventoryLine.java
              api
                ReservationAdvice.java
                ReservationController.java
                ReservationResponses.java
              expiry
                ExpirationProcessor.java
                ExpirationWorker.java
              persistence
                ReservationEntity.java
                ReservationLineEntity.java
                ReservationReader.java
      resources
        application.yml
        db
          migration
            V1__inventory_and_reservations.sql
            V2__reservation_lifecycle_and_idempotency.sql
            V3__checkout_saga_and_payments.sql
    test
      java
        com
          sahaaya
            FoundationIT.java
            reservation
              CheckoutFixture.java
              CheckoutIT.java
              ConcurrentCheckoutIT.java
              HybridTransactionIT.java
              InventoryInvariants.java
              LifecycleFixture.java
              ProviderDurabilityIT.java
              ReservationApiIT.java
              ReservationExpiryIT.java
              ReservationIT.java
              ReservationMigrationIT.java
              ScheduledExpiryIT.java
      resources
        application.properties
mvnw
mvnw.cmd
pom.xml
```

## Manual commit groups and final working tree

Paths marked M are modified and paths marked ?? are new. The groups account for every changed path relative to the baseline.

**feat(db): extend reservation ownership and persist checkout intents**

```text
 M inventory-service/src/main/java/com/sahaaya/reservation/Reservation.java
?? inventory-service/src/main/resources/db/migration/V3__checkout_saga_and_payments.sql
```

**feat(payment): add durable HTTP charge and refund simulator**

```text
 M docker-compose.yml
?? harness/mock-payment-service/Dockerfile
?? harness/mock-payment-service/provider.py
```

**feat(checkout): acquire orders and replay checkout results**

```text
 M inventory-service/src/main/java/com/sahaaya/reservation/api/ReservationController.java
?? inventory-service/src/main/java/com/sahaaya/checkout/CheckoutAcquisition.java
?? inventory-service/src/main/java/com/sahaaya/checkout/CheckoutAdvice.java
?? inventory-service/src/main/java/com/sahaaya/checkout/CheckoutController.java
?? inventory-service/src/main/java/com/sahaaya/checkout/CheckoutKeys.java
?? inventory-service/src/main/java/com/sahaaya/checkout/CheckoutRequest.java
?? inventory-service/src/main/java/com/sahaaya/checkout/CheckoutResponses.java
?? inventory-service/src/main/java/com/sahaaya/idempotency/HttpIdempotency.java
?? inventory-service/src/main/java/com/sahaaya/order/OrderDetails.java
?? inventory-service/src/main/java/com/sahaaya/order/OrderLineView.java
?? inventory-service/src/main/java/com/sahaaya/order/OrderReader.java
?? inventory-service/src/main/java/com/sahaaya/order/OrderView.java
```

**feat(checkout): reconcile payment and compensate fenced saga steps**

```text
?? inventory-service/src/main/java/com/sahaaya/checkout/saga/CheckoutProcessor.java
?? inventory-service/src/main/java/com/sahaaya/checkout/saga/CheckoutWorker.java
?? inventory-service/src/main/java/com/sahaaya/checkout/saga/OwnedStock.java
?? inventory-service/src/main/java/com/sahaaya/checkout/saga/ProvisionalAllocation.java
?? inventory-service/src/main/java/com/sahaaya/checkout/saga/SagaLeases.java
?? inventory-service/src/main/java/com/sahaaya/checkout/saga/SagaTransitions.java
?? inventory-service/src/main/java/com/sahaaya/checkout/saga/SagaWork.java
?? inventory-service/src/main/java/com/sahaaya/payment/PaymentClient.java
```

**test(checkout): exercise concurrency, recovery and payment durability**

```text
 M inventory-service/src/test/java/com/sahaaya/reservation/InventoryInvariants.java
 M inventory-service/src/test/java/com/sahaaya/reservation/LifecycleFixture.java
 M inventory-service/src/test/java/com/sahaaya/reservation/ReservationIT.java
 M inventory-service/src/test/java/com/sahaaya/reservation/ReservationMigrationIT.java
 M inventory-service/src/test/resources/application.properties
?? inventory-service/src/test/java/com/sahaaya/reservation/CheckoutFixture.java
?? inventory-service/src/test/java/com/sahaaya/reservation/CheckoutIT.java
?? inventory-service/src/test/java/com/sahaaya/reservation/ConcurrentCheckoutIT.java
?? inventory-service/src/test/java/com/sahaaya/reservation/ProviderDurabilityIT.java
```

**docs(checkout): record contracts, trade-offs and verification**

```text
 M README.md
 M docs/engineering-decisions.md
?? docs/phase-3-implementation-report.md
```

## Proposed pull request

**feat: implement durable checkout saga, payment reconciliation and compensation**

Checkout now keeps ownership across lost payment responses. The service records one order, intent and saga per reservation before using a separate HTTP provider. A fenced worker reconciles ambiguous calls by stable operation key and atomically sells or releases the original positions. Terminal success and failure responses can be replayed after disconnects.

Java 21 clean verification passed 49 integration tests, including all 35 prior tests. All 24 simultaneous matching HTTP requests returned 201 from one logical checkout. Tests covered late stock rollback, ambiguous charge and refund, provider restart, and stale-worker fencing. Compose applied V3 in place with healthy application, PostgreSQL and payment services.

Review the assessment INR price default, six-decimal destination precision, indefinite key retention and full-refund semantics. Multi-replica chaos verification and optimized allocation are deferred.
