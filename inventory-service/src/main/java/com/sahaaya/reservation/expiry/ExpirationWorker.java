package com.sahaaya.reservation.expiry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "sahaaya.expiry.enabled", havingValue = "true", matchIfMissing = true)
class ExpirationWorker {
    private static final Logger log = LoggerFactory.getLogger(ExpirationWorker.class);
    private final ExpirationProcessor processor;
    private final int limit;

    ExpirationWorker(ExpirationProcessor processor, @Value("${sahaaya.expiry.max-per-sweep:100}") int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("Expiry sweep limit must be positive");
        }
        this.processor = processor;
        this.limit = limit;
    }

    @Scheduled(fixedDelayString = "${sahaaya.expiry.interval:PT1S}")
    void sweep() {
        try {
            for (int count = 0; count < limit; count++) {
                if (!processor.expireOne()) {
                    break;
                }
            }
        } catch (RuntimeException failure) {
            log.atError().addKeyValue("event", "reservation_expiry_failed").setCause(failure)
                    .log("Stopping this sweep after a failed expiration");
        }
    }
}
