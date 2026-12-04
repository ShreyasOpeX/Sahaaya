package com.sahaaya.reservation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestPropertySource(properties = {
        "spring.jpa.properties.hibernate.generate_statistics=true",
        "logging.level.org.hibernate.engine.internal.StatisticalLoggingSessionEventListener=OFF"
})
class ReservationExpiryIT extends LifecycleFixture {
    @Test
    void skipsLockedOldestHoldAndExpiresNextCandidate(@Autowired DataSource source) throws Exception {
        assertThat(post("oldest", cart(1)).statusCode()).isEqualTo(201);
        UUID oldest = onlyId();
        assertThat(post("younger", cart(2)).statusCode()).isEqualTo(201);
        UUID younger = jdbc.queryForObject("SELECT id FROM reservation WHERE id <> ?", UUID.class, oldest);
        makeDue(younger);
        jdbc.update("""
                UPDATE reservation SET created_at = statement_timestamp() - interval '8 minutes',
                        expires_at = statement_timestamp() - interval '3 minutes' WHERE id = ?
                """, oldest);
        var executor = Executors.newSingleThreadExecutor();
        try (var gate = source.getConnection();
                var lock = gate.prepareStatement("SELECT id FROM reservation WHERE id = ? FOR UPDATE")) {
            gate.setAutoCommit(false);
            lock.setObject(1, oldest);
            try (var rows = lock.executeQuery()) {
                assertThat(rows.next()).isTrue();
            }
            assertThat(executor.submit(expiry::expireOne).get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(jdbc.queryForObject("SELECT status FROM reservation WHERE id = ?", String.class, younger))
                    .isEqualTo("EXPIRED");
            balances(4, 1, 9, 0, 6, 0);
            gate.commit();
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(expiry.expireOne()).isTrue();
        InventoryInvariants.verify(jdbc, Map.of(oldest, Map.of(101L, 1), younger, Map.of(101L, 2)));
    }

    @Test
    void independentWorkersReleaseSingleHoldOnce() throws Exception {
        assertThat(post("due", cart(4)).statusCode()).isEqualTo(201);
        UUID id = onlyId();
        makeDue(id);
        var results = race(Collections.nCopies(8, expiry::expireOne));
        assertThat(Collections.frequency(results, true)).isOne();
        assertThat(Collections.frequency(results, false)).isEqualTo(7);
        assertThat(scalar("SELECT count(*) FROM reservation WHERE status = 'EXPIRED' AND expired_at >= expires_at"))
                .isOne();
        balances(5, 0, 9, 0, 6, 0);
        InventoryInvariants.verify(jdbc, Map.of(id, Map.of(101L, 4)));
    }

    @Test
    void workersDrainOverlappingBacklog(@Autowired ReservationService reservations) throws Exception {
        var expected = new HashMap<UUID, Map<Long, Integer>>();
        for (int i = 0; i < 5; i++) {
            var result = reservations.reserve(List.of(new RequestedCartLine(101L, 2), new RequestedCartLine(102L, 1)));
            var id = result.reservation().id();
            makeDue(id);
            expected.put(id, Map.of(101L, 2, 102L, 1));
        }
        var results = race(Collections.nCopies(12, expiry::expireOne));
        assertThat(Collections.frequency(results, true)).isEqualTo(5);
        assertThat(scalar("SELECT count(*) FROM reservation WHERE status = 'EXPIRED'")).isEqualTo(5);
        balances(5, 0, 9, 0, 6, 0);
        InventoryInvariants.verify(jdbc, expected);
    }

    @Test
    void releasesOriginalNodeQuantitiesWhilePreservingAnotherOwnersUnits() throws Exception {
        assertThat(post("multi", cart(5)).statusCode()).isEqualTo(201);
        var multi = onlyId();
        assertThat(post("other", cart(3)).statusCode()).isEqualTo(201);
        balances(2, 3, 4, 5, 6, 0);
        makeDue(multi);
        assertThat(expiry.expireOne()).isTrue();
        assertThat(expiry.expireOne()).isFalse();
        balances(5, 0, 6, 3, 6, 0);
        assertThat(jdbc.queryForList("""
                SELECT quantity FROM reservation_line WHERE reservation_id = ? ORDER BY node_id
                """, Integer.class, multi)).containsExactly(3, 2);
    }

    @Test
    void futureDeadlineKeepsAllInventoryHeld() throws Exception {
        assertThat(post("future", cart(4)).statusCode()).isEqualTo(201);
        assertThat(expiry.expireOne()).isFalse();
        assertThat(scalar("SELECT count(*) FROM reservation WHERE status = 'HELD' AND expired_at IS NULL")).isOne();
        balances(2, 3, 8, 1, 6, 0);
    }

    @Test
    void lateReleaseFailureRollsBackAndCanBeRetried() throws Exception {
        assertThat(post("rollback", cart(4)).statusCode()).isEqualTo(201);
        var id = onlyId();
        makeDue(id);
        // Only the second position can fail and only after the first position has been restored.
        jdbc.execute("""
                CREATE FUNCTION reject_second_release() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.node_id = 22 AND NEW.reserved_quantity < OLD.reserved_quantity
                       AND (SELECT available_quantity FROM inventory WHERE sku_id = 101 AND node_id = 11) = 5 THEN
                        RAISE EXCEPTION 'observed first release';
                    END IF;
                    RETURN NEW;
                END $$
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER reject_release BEFORE UPDATE ON inventory
                    FOR EACH ROW EXECUTE FUNCTION reject_second_release()
                    """);
            assertThatThrownBy(expiry::expireOne).isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("observed first release");
        } finally {
            jdbc.execute("DROP FUNCTION reject_second_release() CASCADE");
        }
        balances(2, 3, 8, 1, 6, 0);
        assertThat(scalar("SELECT count(*) FROM reservation WHERE status = 'HELD' AND expired_at IS NULL")).isOne();
        InventoryInvariants.verify(jdbc, Map.of(id, Map.of(101L, 4)));
        assertThat(expiry.expireOne()).isTrue();
        assertThat(expiry.expireOne()).isFalse();
        balances(5, 0, 9, 0, 6, 0);
    }

    @Test
    void eligibilityAndJpaSnapshotFollowDeadlineAndCommittedRelease(@Autowired EntityManagerFactory factory)
            throws Exception {
        var original = post("original", cart(5));
        assertThat(original.statusCode()).isEqualTo(201);
        var id = onlyId();
        String path = "/reservations/" + id;
        makeDue(id);
        var due = body(get(path));
        assertThat(due.path("status").asText()).isEqualTo("HELD");
        assertThat(due.path("expiredAt").isNull()).isTrue();
        assertThat(due.path("checkoutEligible").booleanValue()).isFalse();
        balances(2, 3, 7, 2, 6, 0);
        assertThat(expiry.expireOne()).isTrue();

        var stats = factory.unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        var current = body(get(path));
        assertThat(stats.getPrepareStatementCount()).isOne();
        assertThat(current.path("status").asText()).isEqualTo("EXPIRED");
        assertThat(current.path("checkoutEligible").booleanValue()).isFalse();
        assertThat(Instant.parse(current.path("expiredAt").asText()))
                .isAfterOrEqualTo(Instant.parse(current.path("expiresAt").asText()));
        assertThat(current.get("lines")).isEqualTo(body(original).get("lines"));
        replayed(original, post("original", cart(5)));
        balances(5, 0, 9, 0, 6, 0);
        InventoryInvariants.verify(jdbc, Map.of(id, Map.of(101L, 5)));
    }

    @Test
    void concurrentNewRequestsAndExpirationsPreserveActiveOwnership() throws Exception {
        for (int i = 0; i < 4; i++) {
            assertThat(post("old-" + i, cart(2)).statusCode()).isEqualTo(201);
        }
        jdbc.queryForList("SELECT id FROM reservation", UUID.class).forEach(this::makeDue);
        var tasks = new ArrayList<Callable<String>>();
        for (int i = 0; i < 12; i++) {
            String key = "new-" + i;
            tasks.add(() -> {
                var result = post(key, cart(1));
                if (result.statusCode() == 201) {
                    return "created";
                }
                error(result, 409, "OUT_OF_STOCK");
                return "short";
            });
            tasks.add(() -> expiry.expireOne() ? "expired" : "idle");
        }
        var results = race(tasks);
        int created = Collections.frequency(results, "created");
        int shortStock = Collections.frequency(results, "short");
        assertThat(created + shortStock).isEqualTo(12);
        assertThat(Collections.frequency(results, "expired")).isEqualTo(4);
        assertThat(created).isBetween(3, 11);
        assertThat(scalar("SELECT count(*) FROM reservation WHERE status = 'HELD'")).isEqualTo(created);
        assertThat(scalar("SELECT count(*) FROM reservation WHERE status = 'EXPIRED'")).isEqualTo(4);
        assertThat(scalar("SELECT sum(reserved_quantity) FROM inventory")).isEqualTo(created);
        assertThat(scalar("SELECT count(*) FROM idempotency_record")).isEqualTo(16);
        var expected = new HashMap<UUID, Map<Long, Integer>>();
        for (String status : List.of("HELD", "EXPIRED")) {
            for (var id : jdbc.queryForList("SELECT id FROM reservation WHERE status = ?", UUID.class, status)) {
                expected.put(id, Map.of(101L, status.equals("EXPIRED") ? 2 : 1));
            }
        }
        InventoryInvariants.verify(jdbc, expected);
        LoggerFactory.getLogger(ReservationExpiryIT.class).info(
                "Mixed reservation/expiry race: created={}, outOfStock={}, expired=4", created, shortStock);
    }
}
