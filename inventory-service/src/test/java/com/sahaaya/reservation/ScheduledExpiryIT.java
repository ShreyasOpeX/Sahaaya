package com.sahaaya.reservation;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestPropertySource(properties = {"sahaaya.expiry.enabled=true", "sahaaya.expiry.interval=PT0.05S",
        "sahaaya.reservation.lifetime=200ms"})
class ScheduledExpiryIT extends LifecycleFixture {
    @Test
    void schedulerRestoresDueInventoryWithoutAnotherRequest() throws Exception {
        var created = post("automatic", cart(4));
        assertThat(created.statusCode()).isEqualTo(201);
        var header = body(created);
        assertThat(Duration.between(Instant.parse(header.get("createdAt").asText()),
                Instant.parse(header.get("expiresAt").asText()))).isEqualTo(Duration.ofMillis(200));
        await().atMost(Duration.ofSeconds(10)).until(() -> scalar("""
                SELECT count(*) FROM reservation WHERE status = 'EXPIRED' AND expired_at >= expires_at
                """) == 1);
        balances(5, 0, 9, 0, 6, 0);
        InventoryInvariants.verify(jdbc, Map.of(onlyId(), Map.of(101L, 4)));
    }
}
