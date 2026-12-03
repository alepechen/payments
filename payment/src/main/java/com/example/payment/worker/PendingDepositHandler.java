package com.example.payment.worker;

import com.example.payment.domain.Payment;
import com.example.payment.domain.PaymentStatus;
import com.example.payment.domain.PaymentType;
import com.example.payment.service.DepositService;
import com.example.payment.service.RetryService;
import com.example.payment.vendor.VendorGateway;
import com.example.payment.vendor.VendorResult;
import com.example.vendor.api.VendorPayment;
import com.example.vendor.api.VendorPaymentStatus;
import com.example.vendor.api.VendorPaymentType;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * DEPOSIT / PENDING: read the vendor payment and credit it, or decline it. No attempt limit: waiting costs
 * nothing, since no money has moved yet.
 */
@Component
class PendingDepositHandler implements StatusHandler {

    private final VendorGateway vendor;
    private final DepositService deposits;
    private final RetryService retries;

    PendingDepositHandler(VendorGateway vendor, DepositService deposits, RetryService retries) {
        this.vendor = vendor;
        this.deposits = deposits;
        this.retries = retries;
    }

    @Override
    public PaymentType type() {
        return PaymentType.DEPOSIT;
    }

    @Override
    public PaymentStatus status() {
        return PaymentStatus.PENDING;
    }

    @Override
    public StepResult handle(Payment p) {
        // no tx around the vendor call
        return switch (vendor.get(p.getVendorPaymentId())) {
            case VendorResult.Success<VendorPayment> s -> {
                settle(p, s.value());
                yield StepResult.DONE;
            }
            case VendorResult.Rejected<VendorPayment> r -> {                             // unknown id (404)
                deposits.decline(p.getId(), "vendor payment %s: %s".formatted(p.getVendorPaymentId(), r.reason()));
                yield StepResult.DONE;
            }
            case VendorResult.Retryable<VendorPayment> r -> {
                retries.scheduleRetry(p.getId(), r.reason());                             // tx: attempts++, back off
                yield StepResult.DONE;
            }
            case VendorResult.Throttled<VendorPayment> t -> {
                retries.deferRetry(p.getId(), t.retryAfter(), t.reason());                // tx: no attempt counted
                yield new StepResult.Throttled(t.retryAfter());
            }
        };
    }

    private void settle(Payment p, VendorPayment payin) {
        if (payin.type() == VendorPaymentType.PAYIN && payin.status() == VendorPaymentStatus.CREATED) {
            retries.scheduleRetry(p.getId(), "payin not completed at the vendor yet");    // may still complete
            return;
        }
        Optional<String> problem = problemWith(payin, p.getAccount().getCurrency());
        if (problem.isPresent()) {
            deposits.decline(p.getId(), problem.get());                                   // tx: DECLINED, no money
        } else {
            deposits.complete(p.getId(), payin.amount(), payin.currency());              // tx: COMPLETED + DEPOSIT
        }
    }

    /** Why this vendor payment can't be credited to an account in {@code accountCurrency}, if it can't. */
    private static Optional<String> problemWith(VendorPayment payin, String accountCurrency) {
        if (payin.type() != VendorPaymentType.PAYIN) {
            return Optional.of("vendor payment %s is a %s, not a payin".formatted(payin.id(), payin.type()));
        }
        if (payin.status() != VendorPaymentStatus.COMPLETED) {
            return Optional.of("vendor payment %s is %s".formatted(payin.id(), payin.status()));
        }
        if (!accountCurrency.equals(payin.currency())) {
            return Optional.of("vendor payment %s is in %s, account is in %s"
                    .formatted(payin.id(), payin.currency(), accountCurrency));
        }
        if (payin.amount() <= 0) {
            return Optional.of("vendor payment %s has amount %d".formatted(payin.id(), payin.amount()));
        }
        return Optional.empty();
    }
}
