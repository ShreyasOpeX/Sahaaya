package com.sahaaya.reservation;

import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
class ReservationMigrationIT {
    @Container
    static final PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:16.13-bookworm");

    @Test
    void upgradesPopulatedV1AndEnforcesLifecycleAndResponseShapes() {
        var source = new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword());
        var jdbc = new JdbcTemplate(source);
        Flyway.configure().dataSource(source).target("1").load().migrate();
        var id = UUID.randomUUID();
        jdbc.update("INSERT INTO sku (id, code, name) VALUES (1, 'A', 'Rice')");
        jdbc.update("INSERT INTO fulfilment_node (id, code, name, type) VALUES (1, 'N', 'Central', 'WAREHOUSE')");
        jdbc.update("INSERT INTO inventory VALUES (1, 1, 5, 2, 3, 0, 1)");
        jdbc.update("""
                INSERT INTO reservation VALUES (?, 'HELD', statement_timestamp(), statement_timestamp() + interval '5 min')
                """, id);
        jdbc.update("INSERT INTO reservation_line VALUES (?, 1, 1, 3)", id);

        var phaseTwo = Flyway.configure().dataSource(source).target("2").load();
        assertThat(phaseTwo.migrate().migrationsExecuted).isOne();
        var flyway = Flyway.configure().dataSource(source).load();
        assertThat(flyway.migrate().migrationsExecuted).isEqualTo(2);
        flyway.validate();
        assertThat(jdbc.queryForObject("SELECT id FROM reservation WHERE status = 'HELD' AND expired_at IS NULL",
                UUID.class)).isEqualTo(id);
        InventoryInvariants.verify(jdbc, Map.of(id, Map.of(1L, 3)));
        assertThatThrownBy(() -> jdbc.update("UPDATE reservation SET status = 'EXPIRED'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE reservation SET status = 'EXPIRED', expired_at = created_at"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE reservation SET expired_at = expires_at"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO idempotency_record(operation_scope, idempotency_key, request_fingerprint, execution_status)
                VALUES ('CREATE_RESERVATION', 'partial', ?, 'COMPLETED')
                """, new byte[32])).isInstanceOf(DataIntegrityViolationException.class);
    }
}
