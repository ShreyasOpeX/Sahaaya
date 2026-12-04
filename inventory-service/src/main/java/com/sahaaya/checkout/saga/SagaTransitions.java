package com.sahaaya.checkout.saga;

import com.sahaaya.checkout.CheckoutKeys;
import com.sahaaya.checkout.CheckoutResponses;
import com.sahaaya.idempotency.StoredResponse;
import com.sahaaya.order.OrderDetails;
import com.sahaaya.payment.PaymentClient.Result;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.sahaaya.checkout.saga.SagaWork.State.*;
import static com.sahaaya.checkout.saga.OwnedStock.requireOne;

@Service
public class SagaTransitions {
    private final JdbcTemplate jdbc;
    private final CheckoutKeys keys;
    private final SagaLeases leases;
    private final OwnedStock stock;
    private final ProvisionalAllocation allocation;
    private final CheckoutResponses responses;
    private final AllocationService planner;

    public SagaTransitions(JdbcTemplate jdbc, CheckoutKeys keys, SagaLeases leases, OwnedStock stock,
            ProvisionalAllocation allocation, CheckoutResponses responses, AllocationService planner) {
        this.jdbc = jdbc;
        this.keys = keys;
        this.leases = leases;
        this.stock = stock;
        this.allocation = allocation;
        this.responses = responses;
        this.planner = planner;
    }

    @Transactional
    public void payment(SagaWork work, Result result) {
        boolean refund = work.state() == REFUND_PENDING || work.state() == REFUND_UNKNOWN;
        if (!refund && work.state() != PAYMENT_PENDING && work.state() != PAYMENT_UNKNOWN)
            throw new IllegalArgumentException("Unexpected payment step");
        var unknown = refund ? REFUND_UNKNOWN : PAYMENT_UNKNOWN;
        switch (result.outcome()) {
            case UNKNOWN -> leases.defer(work, unknown, "PROVIDER_UNRESOLVED");
            case CONFLICT -> leases.defer(work, unknown, "PROVIDER_CONFLICT_REVIEW");
            case PAID -> {
                if (refund) throw new IllegalArgumentException("Expected refund result");
                if (leases.lockValid(work)) leases.finish(work, PAYMENT_PAID, result.reference(), null, null, 0);
            }
            case DECLINED, REFUNDED -> {
                boolean refunded = result.outcome() == com.sahaaya.payment.PaymentClient.Outcome.REFUNDED;
                if (refund != refunded) throw new IllegalArgumentException("Unexpected terminal payment result");
                var key = lockBusinessRows(work);
                if (key == null) return;
                stock.release(stock.lockLines(work));
                var terminal = refunded ? COMPENSATED : PAYMENT_DECLINED;
                transitionOwners(work, "RELEASED", terminal.name());
                leases.finish(work, terminal, refunded ? null : result.reference(),
                        refunded ? result.reference() : null, null, 0);
                var error = refunded ? responses.error(409, "FULFILMENT_COMPENSATED")
                        : responses.error(402, "PAYMENT_DECLINED");
                keys.complete(key, work.id(), error);
            }
        }
    }

    @Transactional
    public void confirm(SagaWork work, com.sahaaya.allocation.Allocator.Decision proposal) {
        if (work.state() != PAYMENT_PAID) throw new IllegalArgumentException("Confirmation requires payment");
        var key = lockBusinessRows(work);
        if (key == null) return;
        java.util.List<OrderDetails.Line> selected;
        try {
            selected = planner.finalizePlan(work, proposal, allocation);
        } catch (ProvisionalAllocation.FulfilmentRejected rejection) {
            leases.finish(work, REFUND_PENDING, null, null, "FULFILMENT_REJECTED", 0);
            return;
        }
        transitionOwners(work, "CONFIRMED", "CONFIRMED");
        leases.finish(work, CONFIRMED, null, null, null, 0);
        var detail = new OrderDetails(work.id(), work.reservationId(), "CONFIRMED", "PAID", work.amount(),
                work.currency(), new OrderDetails.Destination(work.latitude(), work.longitude()), selected);
        StoredResponse success = responses.encode(201, detail, "/orders/" + work.id());
        keys.complete(key, work.id(), success);
    }

    // A terminal write takes the response row first. Duplicate requests only read committed snapshots.
    private String lockBusinessRows(SagaWork work) {
        var key = keys.lockOwner(work.id());
        if (!leases.lockValid(work)) return null;
        if (jdbc.queryForList("SELECT id FROM reservation WHERE id=? AND status='CHECKOUT_IN_PROGRESS' FOR UPDATE",
                java.util.UUID.class, work.reservationId()).isEmpty()
                || jdbc.queryForList("SELECT id FROM customer_order WHERE id=? AND status='PENDING' FOR UPDATE",
                java.util.UUID.class, work.id()).isEmpty())
            throw new DataIntegrityViolationException("Checkout header ownership mismatch");
        return key;
    }

    private void transitionOwners(SagaWork work, String reservationState, String orderState) {
        requireOne(jdbc.update("UPDATE reservation SET status=? WHERE id=? AND status='CHECKOUT_IN_PROGRESS'",
                reservationState, work.reservationId()));
        requireOne(jdbc.update("UPDATE customer_order SET status=?,updated_at=clock_timestamp() WHERE id=? AND status='PENDING'",
                orderState, work.id()));
    }
}
