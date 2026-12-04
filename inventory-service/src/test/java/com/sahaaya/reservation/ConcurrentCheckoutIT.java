package com.sahaaya.reservation;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestPropertySource(properties={"sahaaya.checkout.worker-enabled=true","sahaaya.checkout.wait=4s"})
class ConcurrentCheckoutIT extends CheckoutFixture {
    @Test
    void simultaneousHttpCallersShareOneScheduledCheckout() throws Exception {
        var request = hold();
        List<HttpResponse<byte[]>> wave = race(Collections.nCopies(24, () -> post("/checkout","shared",request)));
        await().atMost(Duration.ofSeconds(15)).until(() -> state().equals("CONFIRMED"));
        var terminal = post("/checkout","shared",request);
        assertThat(terminal.statusCode()).isEqualTo(201);
        int completed = 0;
        for (var response : wave) {
            if (response.statusCode()==503) {
                assertThat(body(response).get("orderId").asText()).isEqualTo(orderId().toString());
            } else {
                replayed(terminal,response);
                completed++;
            }
        }
        LoggerFactory.getLogger(getClass()).info("Concurrent checkout HTTP results: total=24 terminal={} pending={}",
                completed, 24-completed);
        assertThat(scalar("SELECT count(*) FROM customer_order")).isOne();
        assertThat(scalar("SELECT count(*) FROM checkout_saga")).isOne();
        assertThat(scalar("SELECT count(*) FROM idempotency_record WHERE operation_scope='CHECKOUT'")).isOne();
        providerCounts(1,0,0);
    }
}
