package com.example.payment.dto;

import com.example.payment.domain.Payment;
import com.example.payment.domain.PaymentType;

import java.time.Instant;
import java.util.UUID;

/** {@code amount} and {@code currency} are null while a deposit is PENDING. */
public record PaymentResponse(UUID id, PaymentType type, String status,
                              Long amount, String currency, Instant createdAt) {

    public static PaymentResponse from(Payment payment) {
        return new PaymentResponse(payment.getId(), payment.getType(), payment.getStatus().name(),
                payment.getAmount(), payment.getCurrency(), payment.getCreatedAt());
    }
}
