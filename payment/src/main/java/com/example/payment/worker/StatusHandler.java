package com.example.payment.worker;

import com.example.payment.domain.Payment;
import com.example.payment.domain.PaymentStatus;

/** Advances a withdrawal by one step for one status. Exactly one handler per status. */
interface StatusHandler {

    PaymentStatus status();

    StepResult handle(Payment payment);
}
