package com.example.payment.repository;

import com.example.payment.domain.Payment;
import org.springframework.data.jpa.repository.JpaRepository;

import com.example.payment.domain.PaymentStatus;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {
    Optional<Payment> findByClientIdempotencyKey(String key);

    Optional<Payment> findByVendorPaymentId(String vendorPaymentId);

    /** Due payments for the worker. No type filter: every non-terminal status belongs to one type. */
    List<Payment> findTop10ByStatusInAndNextAttemptAtBeforeOrderByNextAttemptAt(
            Collection<PaymentStatus> statuses, Instant now);
}
