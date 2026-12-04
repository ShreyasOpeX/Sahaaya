package com.sahaaya.reservation;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import com.sahaaya.inventory.InventoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static com.sahaaya.reservation.ReservationException.Reason.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@Testcontainers
@Execution(ExecutionMode.SAME_THREAD)
class ReservationIT {
    @Container
    static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:16.13-bookworm");

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", db::getJdbcUrl);
        properties.add("spring.datasource.username", db::getUsername);
        properties.add("spring.datasource.password", db::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired InventoryRepository inventory;
    @Autowired ReservationService service;
    @Autowired ReservationRepository reservations;
    @Autowired PlatformTransactionManager manager;

    @BeforeEach
    void resetDisposableDatabase() {
        jdbc.execute("TRUNCATE idempotency_record, checkout_saga, order_line, customer_order, reservation_line, reservation, inventory, fulfilment_node, sku");
        jdbc.update("INSERT INTO sku (id, code, name) VALUES (1, 'A', 'Rice'), (2, 'B', 'Beans')");
        jdbc.update("""
                INSERT INTO fulfilment_node (id, code, name, type)
                VALUES (1, 'N1', 'Central', 'WAREHOUSE'), (2, 'N2', 'East', 'STORE'),
                       (3, 'N3', 'West', 'STORE')
                """);
    }

    private void stock(long sku, long node, int initial, int safety) {
        jdbc.update("""
                INSERT INTO inventory (sku_id, node_id, initial_quantity, available_quantity,
                                       reserved_quantity, sold_quantity, safety_stock)
                VALUES (?, ?, ?, ?, 0, 0, ?)
                """, sku, node, initial, initial, safety);
    }

    private RequestedCartLine line(long sku, int quantity) {
        return new RequestedCartLine(sku, quantity);
    }

    private void counters(long sku, long node, int available, int reserved, int safety) {
        var actual = jdbc.queryForMap("""
                SELECT available_quantity, reserved_quantity, sold_quantity, safety_stock
                FROM inventory WHERE sku_id = ? AND node_id = ?
                """, sku, node);
        assertThat(actual).isEqualTo(Map.of("available_quantity", available, "reserved_quantity", reserved,
                "sold_quantity", 0, "safety_stock", safety));
    }

    private void rejects(List<RequestedCartLine> cart, ReservationException.Reason reason) {
        assertThatThrownBy(() -> service.reserve(cart)).isInstanceOfSatisfying(ReservationException.class,
                exception -> assertThat(exception.reason()).isEqualTo(reason));
    }

    @Test
    void basicHoldPersistsHeaderLineAndFiveMinuteLifetime() {
        stock(1, 1, 10, 2);
        var result = service.reserve(List.of(line(1, 3)));
        var header = result.reservation();
        assertThat(header.status()).isEqualTo(Reservation.Status.HELD);
        assertThat(Duration.between(header.createdAt(), header.expiresAt())).isEqualTo(Duration.ofMinutes(5));
        assertThat(reservations.find(header.id())).contains(result);
        assertThat(result.lines()).containsExactly(new ReservedInventoryLine(1, 1, 3));
        assertThat(inventory.positions(1)).singleElement().satisfies(p -> {
            assertThat(p.sku().code()).isEqualTo("A");
            assertThat(p.onlineReservable()).isEqualTo(5);
        });
        counters(1, 1, 7, 3, 2);
        InventoryInvariants.verify(jdbc, Map.of(header.id(), Map.of(1L, 3)));
    }

    @Test
    void protectsSafetyStockAtBoundary() {
        stock(1, 1, 10, 2);
        var result = service.reserve(List.of(line(1, 8)));
        rejects(List.of(line(1, 1)), INSUFFICIENT_STOCK);
        counters(1, 1, 2, 8, 2);
        InventoryInvariants.verify(jdbc, Map.of(result.reservation().id(), Map.of(1L, 8)));
    }

    @Test
    void lastUnitRace() throws Exception {
        stock(1, 1, 1, 0);
        race(2, 1, i -> List.of(line(1, 1)), Map.of(1L, 1));
        counters(1, 1, 0, 1, 0);
    }

    @Test
    void hundredBuyersCompeteForEightUnits() throws Exception {
        stock(1, 1, 10, 2);
        race(100, 8, i -> List.of(line(1, 1)), Map.of(1L, 1));
        counters(1, 1, 2, 8, 2);
    }

    @Test
    void rejectsEntireMultiSkuCart() {
        stock(1, 1, 3, 0);
        stock(2, 2, 1, 1);
        rejects(List.of(line(1, 1), line(2, 1)), INSUFFICIENT_STOCK);
        counters(1, 1, 3, 0, 0);
        counters(2, 2, 1, 0, 1);
        InventoryInvariants.verify(jdbc, Map.of());
    }

    @Test
    void rollsBackInventoryAndHeaderOnLateDatabaseFailure() {
        stock(1, 1, 3, 0);
        // This constraint fires only when PostgreSQL already sees the service's uncommitted update.
        jdbc.execute("""
                CREATE FUNCTION reject_test_line() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF (SELECT reserved_quantity FROM inventory WHERE sku_id = NEW.sku_id
                        AND node_id = NEW.node_id) = 2 THEN
                        RAISE EXCEPTION 'observed inventory update before line insert' USING ERRCODE = '23514';
                    END IF;
                    RETURN NEW;
                END $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER reject_line BEFORE INSERT ON reservation_line
                    FOR EACH ROW EXECUTE FUNCTION reject_test_line()
                    """);
            assertThatThrownBy(() -> service.reserve(List.of(line(1, 2))))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasStackTraceContaining("observed inventory update before line insert");
        } finally {
            jdbc.execute("DROP FUNCTION reject_test_line() CASCADE");
        }
        counters(1, 1, 3, 0, 0);
        InventoryInvariants.verify(jdbc, Map.of());
    }

    @Test
    void allocatesAcrossNodesInIdOrderAndReadsDurableLines() {
        stock(1, 3, 8, 2);
        stock(1, 2, 3, 1);
        stock(1, 1, 2, 2);
        stock(2, 2, 1, 0);
        var result = service.reserve(List.of(line(2, 1), line(1, 5)));
        var durable = reservations.find(result.reservation().id()).orElseThrow();
        assertThat(durable.lines()).containsExactly(new ReservedInventoryLine(1, 2, 2),
                new ReservedInventoryLine(1, 3, 3), new ReservedInventoryLine(2, 2, 1));
        counters(1, 1, 2, 0, 2);
        counters(1, 2, 1, 2, 1);
        counters(1, 3, 5, 3, 2);
        counters(2, 2, 0, 1, 0);
        InventoryInvariants.verify(jdbc, Map.of(result.reservation().id(), Map.of(1L, 5, 2L, 1)));
    }

    @Test
    void overlappingCartsInOppositeOrdersComplete() throws Exception {
        stock(1, 1, 20, 0);
        stock(2, 1, 20, 0);
        race(20, 20, i -> i % 2 == 0 ? List.of(line(1, 1), line(2, 1)) : List.of(line(2, 1), line(1, 1)),
                Map.of(1L, 1, 2L, 1));
        counters(1, 1, 0, 20, 0);
        counters(2, 1, 0, 20, 0);
    }

    @Test
    void aggregatesDuplicateLinesUpToIntegerLimit() {
        stock(1, 1, Integer.MAX_VALUE, 0);
        var result = service.reserve(List.of(line(1, Integer.MAX_VALUE - 1), line(1, 1)));
        assertThat(result.lines()).containsExactly(new ReservedInventoryLine(1, 1, Integer.MAX_VALUE));
        counters(1, 1, 0, Integer.MAX_VALUE, 0);
        InventoryInvariants.verify(jdbc, Map.of(result.reservation().id(), Map.of(1L, Integer.MAX_VALUE)));
    }

    @Test
    void validatesInputAndDistinguishesUnknownSkuFromMissingStock() {
        rejects(null, INVALID_CART);
        rejects(List.of(), INVALID_CART);
        rejects(Arrays.asList((RequestedCartLine) null), INVALID_CART);
        rejects(List.of(new RequestedCartLine(null, 1)), INVALID_CART);
        rejects(List.of(line(-1, 1)), INVALID_CART);
        rejects(List.of(line(1, 0)), INVALID_CART);
        rejects(List.of(line(1, -1)), INVALID_CART);
        rejects(Collections.nCopies(101, line(1, 1)), INVALID_CART);
        rejects(List.of(line(1, Integer.MAX_VALUE), line(1, 1)), INVALID_CART);
        rejects(List.of(line(3, 1)), UNKNOWN_SKU);
        rejects(List.of(line(1, 1)), INSUFFICIENT_STOCK);
        InventoryInvariants.verify(jdbc, Map.of());
    }

    @Test
    void databaseEnforcesInvariantsForDirectWriters() {
        stock(1, 1, 10, 2);
        for (String invalid : List.of("available_quantity = -1, reserved_quantity = 11",
                "available_quantity = 1, reserved_quantity = 9", "sold_quantity = 1",
                "reserved_quantity = 2147483647, sold_quantity = 2147483647")) {
            assertThatThrownBy(() -> jdbc.update("UPDATE inventory SET " + invalid))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }
        var result = service.reserve(List.of(line(1, 1)));
        UUID id = result.reservation().id();
        assertThatThrownBy(() -> jdbc.update("UPDATE reservation_line SET quantity = 0"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO reservation_line VALUES (?, 1, 2, 1)", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        InventoryInvariants.verify(jdbc, Map.of(id, Map.of(1L, 1)));
    }

    @Test
    void disjointCartCanCommitWhileFirstSkuIsLocked() throws Exception {
        stock(1, 1, 1, 0);
        stock(2, 1, 1, 0);
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> new TransactionTemplate(manager).execute(status -> {
                inventory.lockPositions(List.of(1L));
                locked.countDown();
                await(release);
                return service.reserve(List.of(line(1, 1)));
            }));
            var second = executor.submit(() -> {
                await(locked);
                try {
                    return service.reserve(List.of(line(2, 1)));
                } finally {
                    release.countDown();
                }
            });
            var outcomes = collect(List.of(first, second));
            InventoryInvariants.verify(jdbc, Map.of(outcomes.get(0).reservation().id(), Map.of(1L, 1),
                    outcomes.get(1).reservation().id(), Map.of(2L, 1)));
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private void race(int attempts, int winners, IntFunction<List<RequestedCartLine>> cart,
            Map<Long, Integer> expectedCart) throws Exception {
        var ready = new CountDownLatch(attempts);
        var start = new CountDownLatch(1);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            var futures = new ArrayList<Future<ReservationResult>>();
            for (int i = 0; i < attempts; i++) {
                var input = cart.apply(i);
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    await(start);
                    try {
                        return service.reserve(input);
                    } catch (ReservationException failure) {
                        if (failure.reason() != INSUFFICIENT_STOCK) {
                            throw failure;
                        }
                        return null;
                    }
                }));
            }
            await(ready);
            start.countDown();
            var successful = new HashMap<UUID, Map<Long, Integer>>();
            int insufficient = 0;
            for (var result : collect(futures)) {
                if (result == null) {
                    insufficient++;
                } else {
                    assertThat(successful.put(result.reservation().id(), expectedCart)).isNull();
                }
            }
            assertThat(successful).hasSize(winners);
            assertThat(insufficient).isEqualTo(attempts - winners);
            InventoryInvariants.verify(jdbc, successful);
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static <T> List<T> collect(List<Future<T>> futures) throws InterruptedException {
        var results = new ArrayList<T>();
        var failures = new AssertionError("Concurrent reservation tasks failed");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        for (var future : futures) {
            try {
                results.add(future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS));
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
                failures.addSuppressed(failure);
            }
        }
        if (failures.getSuppressed().length > 0) {
            throw failures;
        }
        return results;
    }
}
