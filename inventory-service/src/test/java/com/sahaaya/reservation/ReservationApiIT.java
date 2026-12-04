package com.sahaaya.reservation;

import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ReservationApiIT extends LifecycleFixture {
    private static final String TWO_SKUS = """
            {"lines":[{"skuId":101,"quantity":4},{"skuId":102,"quantity":2}]}
            """;

    @Test
    void createsAndReadsExactNodeSpecificHold() throws Exception {
        var response = post("create", TWO_SKUS);
        assertThat(response.statusCode()).isEqualTo(201);
        var id = onlyId();
        var path = "/reservations/" + id;
        assertThat(response.headers().firstValue("Location")).contains(path);
        assertThat(response.headers().firstValue("Content-Type")).contains("application/json");
        var created = body(response);
        assertThat(created.path("reservationId").asText()).isEqualTo(id.toString());
        assertThat(created.path("status").asText()).isEqualTo("HELD");
        var createdAt = Instant.parse(created.path("createdAt").asText());
        var expiresAt = Instant.parse(created.path("expiresAt").asText());
        assertThat(Duration.between(createdAt, expiresAt)).isEqualTo(Duration.ofMinutes(5));
        assertThat(created.get("lines")).isEqualTo(mapper.readTree("""
                [{"skuId":101,"nodeId":11,"quantity":3},{"skuId":101,"nodeId":22,"quantity":1},
                 {"skuId":102,"nodeId":11,"quantity":2}]
                """));
        var retrieved = get(path);
        assertThat(retrieved.statusCode()).isEqualTo(200);
        var current = body(retrieved);
        for (var field : new String[]{"reservationId", "status", "createdAt", "expiresAt", "lines"}) {
            assertThat(current.get(field)).isEqualTo(created.get(field));
        }
        assertThat(current.path("checkoutEligible").booleanValue()).isTrue();
        assertThat(current.path("expiredAt").isNull()).isTrue();
        balances(2, 3, 8, 1, 4, 2);
        InventoryInvariants.verify(jdbc, Map.of(id, Map.of(101L, 4, 102L, 2)));
    }

    @Test
    void sequentialReplayPreservesWireResponseAndStock() throws Exception {
        var first = post("sequential", cart(4));
        assertThat(first.statusCode()).isEqualTo(201);
        for (int attempt = 0; attempt < 3; attempt++) {
            replayed(first, post("sequential", cart(4)));
        }
        assertThat(scalar("SELECT count(*) FROM idempotency_record")).isOne();
        InventoryInvariants.verify(jdbc, Map.of(onlyId(), Map.of(101L, 4)));
        balances(2, 3, 8, 1, 6, 0);
    }

    @Test
    void fiftyConcurrentHttpRequestsCreateOneHold() throws Exception {
        List<HttpResponse<byte[]>> results = race(Collections.nCopies(50, () -> post("simultaneous", cart(2))));
        assertThat(results).hasSize(50);
        HttpResponse<byte[]> first = results.getFirst();
        assertThat(first.statusCode()).isEqualTo(201);
        for (var response : results) {
            replayed(first, response);
        }
        InventoryInvariants.verify(jdbc, Map.of(onlyId(), Map.of(101L, 2)));
        assertThat(scalar("SELECT count(*) FROM idempotency_record")).isOne();
        balances(3, 2, 9, 0, 6, 0);
    }

    @Test
    void duplicateWaitsForUncommittedWinner(@Autowired DataSource source) throws Exception {
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try (var gate = source.getConnection(); var statement = gate.createStatement()) {
            gate.setAutoCommit(false);
            int gatePid;
            try (var lock = statement.executeQuery("""
                    SELECT pg_backend_pid() FROM inventory WHERE sku_id = 101 AND node_id = 11 FOR UPDATE
                    """)) {
                assertThat(lock.next()).isTrue();
                gatePid = lock.getInt(1);
            }
            var first = executor.submit(() -> post("in-flight", cart(1)));
            // The inventory lock is downstream of the claim. Identify the actual waiting backend.
            String waiter = """
                    SELECT pid FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))
                    """;
            await().atMost(Duration.ofSeconds(15)).until(() -> !jdbc.queryForList(waiter, Integer.class, gatePid).isEmpty());
            int winnerPid = scalar(waiter, gatePid);
            var second = executor.submit(() -> post("in-flight", cart(1)));
            await().atMost(Duration.ofSeconds(15)).until(() -> scalar("""
                    SELECT count(*) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))
                    AND query LIKE 'INSERT INTO idempotency_record%'
                    """, winnerPid) == 1);
            assertThat(first.isDone()).isFalse();
            assertThat(second.isDone()).isFalse();
            assertThat(scalar("SELECT count(*) FROM idempotency_record")).isZero();
            assertThat(scalar("SELECT count(*) FROM reservation")).isZero();
            gate.commit();
            var original = first.get(20, TimeUnit.SECONDS);
            var duplicate = second.get(20, TimeUnit.SECONDS);
            assertThat(original.statusCode()).isEqualTo(201);
            replayed(original, duplicate);
            InventoryInvariants.verify(jdbc, Map.of(onlyId(), Map.of(101L, 1)));
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void conflictingCartCannotReplaceOriginal() throws Exception {
        var original = post("conflict", cart(1));
        assertThat(original.statusCode()).isEqualTo(201);
        error(post("conflict", cart(2)), 409, "IDEMPOTENCY_KEY_CONFLICT");
        replayed(original, post("conflict", cart(1)));
        InventoryInvariants.verify(jdbc, Map.of(onlyId(), Map.of(101L, 1)));
    }

    @Test
    void canonicalFingerprintCombinesDuplicatesAndSortsSkus() throws Exception {
        var first = post("equivalent", """
                {"lines":[{"skuId":102,"quantity":2},{"skuId":101,"quantity":1},{"skuId":101,"quantity":3}]}
                """);
        assertThat(first.statusCode()).isEqualTo(201);
        replayed(first, post("equivalent", TWO_SKUS));
        byte[] canonical = ByteBuffer.allocate(24).putLong(101).putInt(4).putLong(102).putInt(2).array();
        assertThat(jdbc.queryForObject("SELECT request_fingerprint FROM idempotency_record", byte[].class))
                .containsExactly(MessageDigest.getInstance("SHA-256").digest(canonical));
        InventoryInvariants.verify(jdbc, Map.of(onlyId(), Map.of(101L, 4, 102L, 2)));
    }

    @Test
    void terminalFailuresReplayAfterAvailabilityChanges() throws Exception {
        assertThat(post("holder", cart(11)).statusCode()).isEqualTo(201);
        var hold = onlyId();
        var depleted = post("short", cart(1));
        error(depleted, 409, "OUT_OF_STOCK");
        makeDue(hold);
        assertThat(expiry.expireOne()).isTrue();
        replayed(depleted, post("short", cart(1)));
        assertThat(post("fresh", cart(1)).statusCode()).isEqualTo(201);

        String missingSku = cart(1).replace("101", "103");
        var unknown = post("unknown", missingSku);
        error(unknown, 400, "UNKNOWN_SKU");
        jdbc.update("INSERT INTO sku (id, code, name) VALUES (103, 'C', 'Oil')");
        replayed(unknown, post("unknown", missingSku));
        error(post("new-key", missingSku), 409, "OUT_OF_STOCK");
        assertThat(scalar("SELECT count(*) FROM reservation")).isEqualTo(2);
        balances(4, 1, 9, 0, 6, 0);
    }

    @Test
    void lateDatabaseFailureRollsBackClaimAndAllWrites() throws Exception {
        // The trigger raises only after observing the header, both lines and both stock transfers.
        jdbc.execute("""
                CREATE FUNCTION fail_completion() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF (SELECT count(*) FROM reservation) = 1 AND (SELECT count(*) FROM reservation_line) = 2
                       AND (SELECT sum(reserved_quantity) FROM inventory) = 4 THEN
                        RAISE EXCEPTION 'test completion failure';
                    END IF;
                    RETURN NEW;
                END $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER fail_completion BEFORE UPDATE ON idempotency_record
                    FOR EACH ROW EXECUTE FUNCTION fail_completion()
                    """);
            error(post("retry", cart(4)), 500, "RESERVATION_OPERATION_FAILED");
        } finally {
            jdbc.execute("DROP FUNCTION fail_completion() CASCADE");
        }
        balances(5, 0, 9, 0, 6, 0);
        assertThat(scalar("SELECT count(*) FROM idempotency_record")).isZero();
        InventoryInvariants.verify(jdbc, Map.of());
        assertThat(post("retry", cart(4)).statusCode()).isEqualTo(201);
        InventoryInvariants.verify(jdbc, Map.of(onlyId(), Map.of(101L, 4)));
    }

    @Test
    void invalidRequestsNeverClaimKey() throws Exception {
        error(post(null, cart(1)), 400, "INVALID_IDEMPOTENCY_KEY");
        error(post("   ", cart(1)), 400, "INVALID_IDEMPOTENCY_KEY");
        error(post("z".repeat(129), cart(1)), 400, "INVALID_IDEMPOTENCY_KEY");
        error(post("invalid", "{"), 400, "MALFORMED_JSON");
        error(post("invalid", cart(1) + "{}"), 400, "MALFORMED_JSON");
        for (String body : new String[]{"{\"lines\":[]}", cart(0), cart(-2), cart(1).replace("101", "null"),
                "{\"lines\":[" + String.join(",", Collections.nCopies(101, "{\"skuId\":101,\"quantity\":1}")) + "]}",
                "{\"lines\":[{\"skuId\":101,\"quantity\":2147483647},{\"skuId\":101,\"quantity\":1}]}"}) {
            error(post("invalid", body), 400, "INVALID_CART");
        }
        error(post("invalid", cart(2).replace(":2", ":1.5")), 400, "MALFORMED_JSON");
        error(get("/reservations/" + UUID.randomUUID()), 404, "RESERVATION_NOT_FOUND");
        assertThat(scalar("SELECT count(*) FROM idempotency_record")).isZero();
        InventoryInvariants.verify(jdbc, Map.of());
    }

    @Test
    void keysPreserveCaseAndAcceptMaximumLength() throws Exception {
        String upper = "X".repeat(128);
        assertThat(post(upper, cart(1)).statusCode()).isEqualTo(201);
        assertThat(post(upper.toLowerCase(java.util.Locale.ROOT), cart(1)).statusCode()).isEqualTo(201);
        assertThat(scalar("SELECT count(*) FROM idempotency_record")).isEqualTo(2);
        assertThat(scalar("SELECT count(*) FROM reservation")).isEqualTo(2);
    }
}
