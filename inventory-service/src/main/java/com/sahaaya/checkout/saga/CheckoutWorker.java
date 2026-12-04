package com.sahaaya.checkout.saga;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name="sahaaya.checkout.worker-enabled", havingValue="true", matchIfMissing=true)
class CheckoutWorker {
    private final CheckoutProcessor processor;
    private final int batch;
    CheckoutWorker(CheckoutProcessor processor, @Value("${sahaaya.checkout.batch:8}") int batch) {
        if (batch < 1) throw new IllegalArgumentException("Checkout batch must be positive");
        this.processor = processor;
        this.batch = batch;
    }

    @Scheduled(fixedDelayString = "${sahaaya.checkout.interval:PT0.1S}")
    void sweep() {
        for (int i = 0; i < batch && processor.processOne(); i++) {
            // Each iteration releases its lease and commits independently.
        }
    }
}
