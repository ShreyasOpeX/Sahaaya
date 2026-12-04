package com.sahaaya.reservation;

import java.util.UUID;
import com.sahaaya.checkout.saga.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties="sahaaya.checkout.wait=0ms")
class AllocationIT extends CheckoutFixture {
    @Test void revalidatesLostCapacity(@Autowired SagaLeases leases,@Autowired AllocationService planner,
            @Autowired SagaTransitions transitions) throws Exception {
        assertThat(post("/checkout","a",hold()).statusCode()).isEqualTo(503);
        step("PAYMENT_PAID");
        var work=leases.claim(UUID.randomUUID()).orElseThrow();
        var plan=planner.propose(work);
        assertThat(plan.selected().nodes()).containsExactly(22L);
        assertThat(post("other",cart(6)).statusCode()).isEqualTo(201);
        transitions.confirm(work,plan);
        var explanation=body(get("/orders/"+orderId()+"/allocation/explanation"));
        assertThat(explanation.path("fallbackReason").asText()).isEqualTo("CAPACITY_CHANGED");
        assertThat(explanation.path("shipmentCount").asInt()).isEqualTo(2);
        balances(2,0,1,6,6,0);
    }

    @Test void reallocationRollsBackThenRecordsHistoricalDecision() throws Exception {
        assertThat(post("/checkout","a",hold()).statusCode()).isEqualTo(503);
        step("PAYMENT_PAID");
        jdbc.execute("""
                CREATE FUNCTION fail_move() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                  IF NEW.node_id=22 AND NEW.sold_quantity=5 AND
                      (SELECT available_quantity FROM inventory WHERE sku_id=101 AND node_id=11)=5 THEN
                    RAISE EXCEPTION 'prior release observed' USING ERRCODE='40001';
                  END IF;
                  RETURN NEW;
                END $$
                """);
        try {
            jdbc.execute("CREATE TRIGGER fail_move BEFORE UPDATE ON inventory FOR EACH ROW EXECUTE FUNCTION fail_move()");
            step("PAYMENT_PAID");
            owned();
        } finally { jdbc.execute("DROP FUNCTION fail_move() CASCADE"); }
        step("CONFIRMED");
        balances(5,0,4,0,6,0);
        var path="/orders/"+orderId()+"/allocation/explanation";
        var decision=body(get(path));
        assertThat(decision.path("shipmentCount").asInt()).isOne();
        jdbc.update("UPDATE fulfilment_node SET latitude=30");
        assertThat(body(get(path))).isEqualTo(decision);
    }
}
