package com.example.payment.exception;

import com.example.payment.domain.PaymentStatus;

import java.util.UUID;

public class IllegalStateTransitionException extends RuntimeException {

    private final UUID paymentId;
    private final PaymentStatus from;
    private final PaymentStatus to;

    public IllegalStateTransitionException(UUID paymentId, PaymentStatus from, PaymentStatus to) {
        super("Payment %s: transition %s -> %s is not allowed".formatted(paymentId, from, to));
        this.paymentId = paymentId;
        this.from = from;
        this.to = to;
    }

    public UUID getPaymentId() { return paymentId; }
    public PaymentStatus getFrom() { return from; }
    public PaymentStatus getTo() { return to; }
}
