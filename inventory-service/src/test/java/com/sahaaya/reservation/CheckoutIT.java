package com.sahaaya.reservation;

import java.net.http.HttpResponse;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import com.sahaaya.checkout.saga.*;
import com.sahaaya.payment.PaymentClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;

@TestPropertySource(properties="sahaaya.checkout.wait=0ms")
class CheckoutIT extends CheckoutFixture {
    @MockitoSpyBean ProvisionalAllocation allocation;

    private void pending(String key, String request) throws Exception {
        var response = post("/checkout",key,request);
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.headers().firstValue("Retry-After")).contains("1");
        assertThat(body(response).path("orderId").asText()).isEqualTo(orderId().toString());
    }

    @Test
    void snapshotsPricesAndConfirmsExactPositionsAndWireResult() throws Exception {
        jdbc.update("UPDATE inventory SET safety_stock=7 WHERE sku_id=101 AND node_id=22");
        jdbc.update("UPDATE sku SET price_minor_units=421 WHERE id=101");
        var request = hold();
        pending("pay",request);
        var path = "/orders/" + orderId();
        assertThat(body(get(path)).path("status").asText()).isEqualTo("PENDING");
        jdbc.update("UPDATE sku SET price_minor_units=1 WHERE id=101");
        step("PAYMENT_PAID");
        step("CONFIRMED");
        var first = post("/checkout","pay",request);
        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(first.headers().firstValue("Location")).contains(path);
        var detail = body(first);
        assertThat(detail.path("totalAmountMinorUnits").longValue()).isEqualTo(2105);
        assertThat(detail.path("shipmentCount").intValue()).isEqualTo(2);
        assertThat(detail.path("lines")).isEqualTo(mapper.readTree("""
                [{"skuId":101,"nodeId":11,"quantity":3,"unitPriceMinorUnits":421},
                 {"skuId":101,"nodeId":22,"quantity":2,"unitPriceMinorUnits":421}]
                """));
        assertThat(body(get(path))).isEqualTo(detail);
        replayed(first,post("/checkout","pay",request.replace("12.9716","12.971600")));
        balances(2,0,7,0,6,0);
        providerCounts(1,0,0);
    }

    @Test
    void declineReleasesExactlyOnceAndReplays() throws Exception {
        outcomes("DECLINED","REFUNDED");
        var request = hold();
        pending("pay",request);
        step("PAYMENT_DECLINED");
        var failed = post("/checkout","pay",request);
        error(failed,402,"PAYMENT_DECLINED");
        replayed(failed,post("/checkout","pay",request));
        balances(5,0,9,0,6,0);
        providerCounts(0,1,0);
    }

    @Test
    void unknownChargeKeepsOwnershipBeyondDeadlineThenConfirms() throws Exception {
        outcomes("TIMEOUT_PAID","REFUNDED");
        var request = hold();
        pending("pay",request);
        step("PAYMENT_UNKNOWN");
        makeDue(onlyId());
        assertThat(expiry.expireOne()).isFalse();
        owned();
        providerCounts(1,0,0);
        step("PAYMENT_PAID");
        step("CONFIRMED");
        providerCounts(1,0,0);
    }

    @Test
    void unknownNegativeChargeReleasesOnlyAfterLookup() throws Exception {
        outcomes("TIMEOUT_DECLINED","REFUNDED");
        pending("pay",hold());
        step("PAYMENT_UNKNOWN");
        owned();
        step("PAYMENT_DECLINED");
        balances(5,0,9,0,6,0);
        providerCounts(0,1,0);
    }

    @Test
    void concurrentDifferentKeysOnlyOneAcquiresOwnership() throws Exception {
        var request = hold();
        var outcomes = race(List.<Callable<HttpResponse<byte[]>>>of(
                () -> post("/checkout","first",request), () -> post("/checkout","second",request)));
        assertThat(outcomes).extracting(HttpResponse::statusCode).containsExactlyInAnyOrder(409,503);
        var conflict = outcomes.stream().filter(r -> r.statusCode()==409).findFirst().orElseThrow();
        error(conflict,409,"RESERVATION_ALREADY_OWNED");
        step("PAYMENT_PAID");
        step("CONFIRMED");
        assertThat(scalar("SELECT count(*) FROM checkout_saga")).isOne();
        assertThat(scalar("SELECT count(*) FROM customer_order")).isOne();
        providerCounts(1,0,0);
    }

    @Test
    void keyConflictCannotAlterOriginal() throws Exception {
        var request = hold();
        pending("same",request);
        error(post("/checkout","same",request.replace("77.5946","80")),409,"IDEMPOTENCY_KEY_CONFLICT");
        step("PAYMENT_PAID");
        step("CONFIRMED");
        assertThat(post("/checkout","same",request).statusCode()).isEqualTo(201);
    }

    @Test
    void deadlineRejectsBeforeAndAfterExpiration() throws Exception {
        var request = hold();
        makeDue(onlyId());
        error(post("/checkout","before",request),409,"RESERVATION_EXPIRED");
        owned();
        assertThat(expiry.expireOne()).isTrue();
        error(post("/checkout","after",request),409,"RESERVATION_EXPIRED");
        providerCounts(0,0,0);
    }

    @Test
    void expiryAndCheckoutRaceAtDueHeader() throws Exception {
        var request = hold();
        makeDue(onlyId());
        var results = race(List.<Callable<Integer>>of(() -> post("/checkout","race",request).statusCode(),
                () -> expiry.expireOne() ? 1 : 0));
        assertThat(results.getFirst()).isEqualTo(409);
        if (results.getLast() == 0) assertThat(expiry.expireOne()).isTrue();
        assertThat(expiry.expireOne()).isFalse();
        assertThat(scalar("SELECT count(*) FROM checkout_saga")).isZero();
        balances(5,0,9,0,6,0);
    }

    @Test
    void lateSoldTransferFailureRollsBackAndRetriesWithoutRefund() throws Exception {
        jdbc.update("UPDATE inventory SET safety_stock=7 WHERE sku_id=101 AND node_id=22");
        var request = hold();
        pending("pay",request);
        step("PAYMENT_PAID");
        jdbc.execute("""
                CREATE FUNCTION interrupt_sale() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                   IF NEW.node_id=22 AND (SELECT sold_quantity FROM inventory WHERE sku_id=101 AND node_id=11)=3 THEN
                      RAISE EXCEPTION 'observed prior sale' USING ERRCODE='40001';
                   END IF;
                   RETURN NEW;
                END $$
                """);
        try {
            jdbc.execute("CREATE TRIGGER interrupt_sale BEFORE UPDATE ON inventory FOR EACH ROW EXECUTE FUNCTION interrupt_sale()");
            step("PAYMENT_PAID");
            assertThat(scalar("SELECT count(*) FROM checkout_saga WHERE last_error='TECHNICAL_RETRY'")).isOne();
            assertThat(scalar("SELECT count(*) FROM order_line")).isZero();
            owned();
            providerCounts(1,0,0);
        } finally {
            jdbc.execute("DROP FUNCTION interrupt_sale() CASCADE");
        }
        step("CONFIRMED");
        providerCounts(1,0,0);
    }

    @Test
    void refundTimeoutAndCompetingRetriesCompensateOnce() throws Exception {
        outcomes("PAID","TIMEOUT_REFUNDED");
        doThrow(new ProvisionalAllocation.FulfilmentRejected()).when(allocation).select(anyList(),anyLong());
        var request = hold();
        pending("refund",request);
        step("PAYMENT_PAID");
        step("REFUND_PENDING");
        providerCounts(1,0,0);
        step("REFUND_UNKNOWN");
        providerCounts(1,0,1);
        owned();
        due();
        var results = race(Collections.nCopies(6,processor::processOne));
        assertThat(Collections.frequency(results,true)).isOne();
        assertThat(state()).isEqualTo("COMPENSATED");
        var failed = post("/checkout","refund",request);
        error(failed,409,"FULFILMENT_COMPENSATED");
        replayed(failed,post("/checkout","refund",request));
        balances(5,0,9,0,6,0);
        providerCounts(1,0,1);
    }

    @Test
    void lostPaidReceiptAndStaleLeaseCannotOverwriteReclaimedWork(@Autowired SagaLeases leases,
            @Autowired PaymentClient client,@Autowired SagaTransitions transitions) throws Exception {
        pending("pay",hold());
        var lost = leases.claim(UUID.randomUUID()).orElseThrow();
        var paid = client.exchange(lost,false,false);
        assertThat(paid.outcome()).isEqualTo(PaymentClient.Outcome.PAID);
        assertThat(state()).isEqualTo("PAYMENT_PENDING");
        assertThat(leases.claim(UUID.randomUUID())).isEmpty();
        jdbc.update("UPDATE checkout_saga SET lease_until=clock_timestamp()-interval '1 second'");
        var current = leases.claim(UUID.randomUUID()).orElseThrow();
        assertThat(current.fence()).isGreaterThan(lost.fence());
        transitions.payment(lost,paid);
        assertThat(state()).isEqualTo("PAYMENT_PENDING");
        transitions.payment(current,client.exchange(current,false,false));
        step("CONFIRMED");
        transitions.payment(lost,paid);
        assertThat(state()).isEqualTo("CONFIRMED");
        providerCounts(1,0,0);
    }

    @Test
    void invalidInputsAndOverflowNeverCharge() throws Exception {
        var request = hold();
        error(post("/checkout",null,request),400,"INVALID_IDEMPOTENCY_KEY");
        for (var invalid : List.of("{",request.replace(onlyId().toString(),"bad"),
                request.replace("12.9716","91"),request.replace("77.5946","-181"),
                request.replace("12.9716","0.0000001"),request.replace("12.9716","\"NaN\""))) {
            error(post("/checkout","invalid",invalid),400,"INVALID_CHECKOUT_REQUEST");
        }
        error(post("/checkout","missing",request(UUID.randomUUID())),404,"RESERVATION_NOT_FOUND");
        error(get("/orders/"+UUID.randomUUID()),404,"ORDER_NOT_FOUND");
        jdbc.update("UPDATE sku SET price_minor_units=9223372036854775807 WHERE id=101");
        error(post("/checkout","overflow",request),400,"AMOUNT_OVERFLOW");
        assertThat(scalar("SELECT count(*) FROM checkout_saga")).isZero();
        owned();
        providerCounts(0,0,0);
    }
}
