package com.sahaaya.checkout.saga;

import java.util.UUID;
import com.sahaaya.payment.PaymentClient;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

@Service
public class CheckoutProcessor {
    private final UUID owner = UUID.randomUUID();
    private final SagaLeases leases;
    private final SagaTransitions transitions;
    private final PaymentClient provider;
    private final AllocationService planner;

    public CheckoutProcessor(SagaLeases leases, SagaTransitions transitions, PaymentClient provider, AllocationService planner) {
        this.leases = leases;
        this.transitions = transitions;
        this.provider = provider;
        this.planner = planner;
    }

    public boolean processOne() {
        var candidate = leases.claim(owner);
        if (candidate.isEmpty()) return false;
        var work = candidate.get();
        try {
            switch (work.state()) {
                case PAYMENT_PAID -> transitions.confirm(work, planner.propose(work));
                case PAYMENT_PENDING, PAYMENT_UNKNOWN, REFUND_PENDING, REFUND_UNKNOWN -> {
                    boolean refund = work.state() == SagaWork.State.REFUND_PENDING || work.state() == SagaWork.State.REFUND_UNKNOWN;
                    boolean reconcile = work.state() == SagaWork.State.PAYMENT_UNKNOWN || work.state() == SagaWork.State.REFUND_UNKNOWN;
                    transitions.payment(work, provider.exchange(work, refund, reconcile));
                }
                default -> throw new IllegalStateException("Terminal saga was selected");
            }
        } catch (SagaLeases.StaleLease lost) {
            LoggerFactory.getLogger(getClass()).info("Discarded stale result saga={} fence={}", work.id(), work.fence());
        } catch (RuntimeException failure) {
            String reason = failure instanceof DataIntegrityViolationException || failure instanceof ArithmeticException
                    ? "INTEGRITY_REVIEW" : "TECHNICAL_RETRY";
            LoggerFactory.getLogger(getClass()).error("Checkout step failed saga={} state={} classification={}",
                    work.id(), work.state(), reason, failure);
            leases.defer(work, work.state(), reason);
        }
        return true;
    }
}
