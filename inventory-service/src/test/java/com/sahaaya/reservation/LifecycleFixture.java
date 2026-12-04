package com.sahaaya.reservation;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sahaaya.reservation.expiry.ExpirationProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
abstract class LifecycleFixture {
    @Container
    static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:16.13-bookworm");

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", db::getJdbcUrl);
        properties.add("spring.datasource.username", db::getUsername);
        properties.add("spring.datasource.password", db::getPassword);
    }

    JdbcTemplate jdbc;
    ExpirationProcessor expiry;
    ObjectMapper mapper;
    private HttpClient client;
    private URI origin;

    @BeforeEach
    void seed(@Autowired JdbcTemplate jdbc, @Autowired ExpirationProcessor expiry, @Autowired ObjectMapper mapper,
            @LocalServerPort int port) {
        this.jdbc = jdbc;
        this.expiry = expiry;
        this.mapper = mapper;
        client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10)).build();
        origin = URI.create("http://localhost:" + port);
        jdbc.execute("TRUNCATE idempotency_record, checkout_saga, order_line, customer_order, reservation_line, reservation, inventory, fulfilment_node, sku");
        jdbc.update("INSERT INTO sku (id, code, name) VALUES (101, 'A', 'Rice'), (102, 'B', 'Beans')");
        jdbc.update("""
                INSERT INTO fulfilment_node (id, code, name, type)
                VALUES (11, 'N1', 'Central', 'WAREHOUSE'), (22, 'N2', 'East', 'STORE')
                """);
        jdbc.update("""
                INSERT INTO inventory (sku_id, node_id, initial_quantity, available_quantity,
                                       reserved_quantity, sold_quantity, safety_stock)
                VALUES (101, 11, 5, 5, 0, 0, 2), (101, 22, 9, 9, 0, 0, 1), (102, 11, 6, 6, 0, 0, 1)
                """);
    }

    @AfterEach
    void reconcile() {
        try {
            InventoryInvariants.verifyLedger(jdbc);
        } finally {
            client.close();
        }
    }

    static String cart(int quantity) {
        return "{\"lines\":[{\"skuId\":101,\"quantity\":" + quantity + "}]}";
    }

    HttpResponse<byte[]> post(String key, String body) throws Exception {
        return post("/reservations", key, body);
    }

    HttpResponse<byte[]> post(String path, String key, String body) throws Exception {
        var request = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json");
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return client.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }

    HttpResponse<byte[]> get(String path) throws Exception {
        var request = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(30)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
    }

    JsonNode body(HttpResponse<byte[]> response) throws Exception {
        return mapper.readTree(response.body());
    }

    static void replayed(HttpResponse<byte[]> original, HttpResponse<byte[]> replay) {
        assertThat(replay.statusCode()).isEqualTo(original.statusCode());
        assertThat(replay.body()).containsExactly(original.body());
        for (String name : List.of("Content-Type", "Location")) {
            assertThat(replay.headers().allValues(name)).isEqualTo(original.headers().allValues(name));
        }
    }

    static void error(HttpResponse<byte[]> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(new String(response.body(), StandardCharsets.UTF_8)).isEqualTo("{\"code\":\"" + code + "\"}");
    }

    int scalar(String sql, Object... arguments) {
        return jdbc.queryForObject(sql, Integer.class, arguments);
    }

    UUID onlyId() {
        return jdbc.queryForObject("SELECT id FROM reservation", UUID.class);
    }

    void makeDue(UUID id) {
        assertThat(jdbc.update("""
                UPDATE reservation SET created_at = statement_timestamp() - interval '6 minutes',
                                       expires_at = statement_timestamp() - interval '1 minute' WHERE id = ?
                """, id)).isOne();
    }

    void balances(int... expectedByPosition) {
        var actual = jdbc.query("""
                SELECT available_quantity, reserved_quantity FROM inventory ORDER BY sku_id, node_id
                """, (row, n) -> new int[] {row.getInt(1), row.getInt(2)});
        assertThat(actual.stream().flatMapToInt(java.util.Arrays::stream).toArray()).containsExactly(expectedByPosition);
    }

    static <T> List<T> race(List<Callable<T>> tasks) throws Exception {
        var ready = new CountDownLatch(tasks.size());
        var start = new CountDownLatch(1);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var futures = new ArrayList<Future<T>>();
        try {
            for (var task : tasks) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(15, TimeUnit.SECONDS)).isTrue();
                    return task.call();
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            var results = new ArrayList<T>();
            var failures = new AssertionError("Concurrent lifecycle operations failed");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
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
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }
}
