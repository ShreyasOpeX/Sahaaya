package com.sahaaya.reservation;

import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HybridTransactionIT extends LifecycleFixture {
    // Test-only write mapping to an existing Flyway table. Production entities remain read-only.
    @Entity(name = "TransactionProbeSku")
    @Table(name = "sku")
    static class ProbeSku {
        @Id long id;
        String code;
        String name;
    }

    @Test
    void flushedJpaInsertAndJdbcInsertRollBackTogether(@Autowired EntityManager entityManager,
            @Autowired JpaTransactionManager manager) {
        var transaction = new TransactionTemplate(manager);
        assertThatThrownBy(() -> transaction.executeWithoutResult(tx -> {
            var sku = new ProbeSku();
            sku.id = 301;
            sku.code = "probe";
            sku.name = "Transaction probe";
            entityManager.persist(sku);
            entityManager.flush();
            // This FK insert requires JDBC to see the uncommitted JPA row on the same connection.
            assertThat(jdbc.update("""
                    INSERT INTO inventory (sku_id, node_id, initial_quantity, available_quantity,
                            reserved_quantity, sold_quantity, safety_stock) VALUES (301, 11, 7, 7, 0, 0, 0)
                    """)).isOne();
            assertThat(scalar("SELECT count(*) FROM sku JOIN inventory ON sku.id = inventory.sku_id WHERE sku.id = 301"))
                    .isOne();
            throw new IllegalStateException("rollback transaction probe");
        })).isInstanceOf(IllegalStateException.class).hasMessage("rollback transaction probe");
        transaction.executeWithoutResult(tx -> {
            assertThat(scalar("SELECT count(*) FROM sku WHERE id = 301")).isZero();
            assertThat(scalar("SELECT count(*) FROM inventory WHERE sku_id = 301")).isZero();
        });
    }
}
