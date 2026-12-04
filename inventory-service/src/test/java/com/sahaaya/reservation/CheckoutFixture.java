package com.sahaaya.reservation;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import com.sahaaya.checkout.saga.CheckoutProcessor;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.utility.MountableFile;
import org.testcontainers.images.builder.Transferable;

import static org.assertj.core.api.Assertions.assertThat;

abstract class CheckoutFixture extends LifecycleFixture {
    @Container
    static final GenericContainer<?> provider = new GenericContainer<>("python:3.12.10-slim-bookworm")
            .withCopyFileToContainer(MountableFile.forHostPath(Path.of("../harness/mock-payment-service/provider.py")),
                    "/app/provider.py")
            .withEnv("PAYMENT_DB","/tmp/payment.sqlite").withEnv("PAYMENT_TEST_SETTINGS","/tmp/settings.json")
            .withEnv("PAYMENT_AMBIGUOUS_DELAY_SECONDS","2")
            .withCommand("python","/app/provider.py").withExposedPorts(8090)
            .waitingFor(Wait.forHttp("/health").forPort(8090));

    @DynamicPropertySource
    static void payments(DynamicPropertyRegistry p) {
        p.add("sahaaya.payment.url", () -> providerUri().toString());
        p.add("sahaaya.payment.response-timeout", () -> "500ms");
        p.add("sahaaya.checkout.backoff", () -> "50ms");
        p.add("sahaaya.checkout.max-backoff", () -> "1s");
    }

    static URI providerUri() {
        return URI.create("http://" + provider.getHost() + ":" + provider.getMappedPort(8090));
    }

    CheckoutProcessor processor;

    @BeforeEach
    void paymentFixture(@Autowired CheckoutProcessor processor) throws Exception {
        this.processor = processor;
        providerSql("DELETE FROM operation");
        outcomes("PAID", "REFUNDED");
    }

    void outcomes(String charge, String refund) {
        provider.copyFileToContainer(Transferable.of("{\"charges\":\"" + charge + "\",\"refunds\":\"" + refund + "\"}"),
                "/tmp/settings.json");
    }

    String providerSql(String sql) throws Exception {
        var result = provider.execInContainer("python","-c", """
                import sqlite3,sys
                with sqlite3.connect('/tmp/payment.sqlite') as db:
                    print('\\n'.join('|'.join(map(str,row)) for row in db.execute(sys.argv[1])))
                """, sql);
        assertThat(result.getExitCode()).withFailMessage(result.getStderr()).isZero();
        return result.getStdout().trim();
    }

    void providerCounts(int paid, int declined, int refunded) throws Exception {
        assertThat(providerSql("""
                SELECT count(*) FILTER(WHERE status='PAID'),count(*) FILTER(WHERE status='DECLINED'),
                       count(*) FILTER(WHERE status='REFUNDED') FROM operation
                """)).isEqualTo(paid + "|" + declined + "|" + refunded);
        assertThat(providerSql("""
                SELECT count(*) FROM operation r LEFT JOIN operation c ON c.kind='charges' AND c.key=r.original_key
                WHERE r.kind='refunds' AND (c.key IS NULL OR c.status<>'PAID' OR c.amount<>r.amount OR c.currency<>r.currency)
                """)).isEqualTo("0");
    }

    String request(UUID reservation) {
        return "{\"reservationId\":\"" + reservation + "\",\"destination\":{\"latitude\":12.9716,\"longitude\":77.5946}}";
    }

    String hold() throws Exception {
        assertThat(post("hold",cart(5)).statusCode()).isEqualTo(201);
        return request(onlyId());
    }

    String state() {
        return jdbc.queryForObject("SELECT state FROM checkout_saga", String.class);
    }

    UUID orderId() {
        return jdbc.queryForObject("SELECT id FROM customer_order", UUID.class);
    }

    void due() {
        jdbc.update("UPDATE checkout_saga SET next_attempt_at=clock_timestamp()");
    }

    void step(String expected) {
        due();
        assertThat(processor.processOne()).isTrue();
        assertThat(state()).isEqualTo(expected);
    }

    void owned() {
        balances(2,3,7,2,6,0);
        InventoryInvariants.verifyLedger(jdbc);
    }
}
