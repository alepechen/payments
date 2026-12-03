package com.example.payment.worker;

import com.example.payment.domain.Payment;
import com.example.payment.domain.PaymentStatus;
import com.example.payment.domain.PaymentType;

/**
 * Advances a payment by one step for one status. Exactly one handler per status: each non-terminal status
 * belongs to one payment type, which the handler declares so the worker can check it.
 */
interface StatusHandler {

    PaymentType type();

    PaymentStatus status();

    StepResult handle(Payment payment);
}
