package com.example.payment.service;

import com.example.payment.domain.Payment;
import com.example.payment.repository.PaymentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * When the worker should look at a payment again, for any payment type. One short transaction each;
 * a terminal payment is left alone.
 */
@Service
public class RetryService {

    private static final Duration MAX_BACKOFF = Duration.ofMinutes(10);
    private static final Duration FAILURE_BACKOFF = Duration.ofSeconds(30);

    private final PaymentRepository payments;

    public RetryService(PaymentRepository payments) {
        this.payments = payments;
    }

    /** A failed attempt: attempts++ and back off min(2^attempts x 1s, 10 min) plus jitter. */
    @Transactional
    public void scheduleRetry(UUID id, String error) {
        Optional<Payment> found = payments.findById(id).filter(p -> !p.getStatus().isTerminal());
        found.ifPresent(p -> {
            long seconds = 1L << Math.min(p.getAttempts() + 1, 20);
            Duration delay = Duration.ofSeconds(seconds);
            if (delay.compareTo(MAX_BACKOFF) > 0) delay = MAX_BACKOFF;
            delay = delay.plusMillis(ThreadLocalRandom.current().nextLong(1000));
            p.recordRetry(error, Instant.now().plus(delay));
        });
    }

    /** Throttled: try again after retryAfter, without counting an attempt. */
    @Transactional
    public void deferRetry(UUID id, Duration retryAfter, String reason) {
        payments.findById(id).filter(p -> !p.getStatus().isTerminal())
                .ifPresent(p -> p.deferUntil(Instant.now().plus(retryAfter), reason));
    }

    /**
     * The step itself blew up (a bug or an integration problem): remember why and back off, without
     * counting an attempt. An unexpected error must never lead to a release.
     */
    @Transactional
    public void recordFailure(UUID id, String error) {
        Duration delay = FAILURE_BACKOFF.plusMillis(ThreadLocalRandom.current().nextLong(5000));
        payments.findById(id).filter(p -> !p.getStatus().isTerminal())
                .ifPresent(p -> p.deferUntil(Instant.now().plus(delay), error));
    }
}
