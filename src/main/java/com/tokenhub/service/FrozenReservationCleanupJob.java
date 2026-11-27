package com.tokenhub.service;

import com.tokenhub.config.BillingProperties;
import com.tokenhub.mapper.ModelRequestMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

@Component
public class FrozenReservationCleanupJob {
    private static final Logger log = LoggerFactory.getLogger(FrozenReservationCleanupJob.class);
    private final ModelRequestMapper requests;
    private final TokenReservationService reservations;
    private final BillingProperties billing;

    public FrozenReservationCleanupJob(ModelRequestMapper requests, TokenReservationService reservations,
                                       BillingProperties billing) {
        this.requests = requests;
        this.reservations = reservations;
        this.billing = billing;
    }

    @Scheduled(fixedDelay = 60000)
    public void releaseExpired() {
        var now = LocalDateTime.now();
        var cutoff = now.minusSeconds(billing.getReservationTimeoutSeconds());
        for (var request : requests.listExpired(cutoff, now)) {
            try {
                reservations.expire(request.getRequestId());
            } catch (RuntimeException exception) {
                log.error("Failed to finalize expired reservation requestId={}", request.getRequestId(), exception);
            }
        }
        for (var request : requests.listUnsettledStreamUsage()) {
            try {
                reservations.reconcileStreamUsage(request.getRequestId(), request.getInputTokens(), request.getOutputTokens());
            } catch (RuntimeException exception) {
                log.error("Failed to settle staged stream usage requestId={}", request.getRequestId(), exception);
            }
        }
    }
}
