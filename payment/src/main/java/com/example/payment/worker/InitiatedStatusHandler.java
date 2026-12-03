package com.example.payment.worker;

import com.example.payment.domain.Payment;
import com.example.payment.domain.PaymentStatus;
import com.example.payment.domain.PaymentType;
import com.example.payment.service.AccountService;
import com.example.payment.service.RetryService;
import com.example.payment.vendor.VendorGateway;
import com.example.payment.vendor.VendorResult;
import com.example.vendor.api.VendorPayment;
import org.springframework.stereotype.Component;

@Component
class InitiatedStatusHandler implements StatusHandler {

    private final VendorGateway vendor;
    private final AccountService accountService;
    private final RetryService retries;

    InitiatedStatusHandler(VendorGateway vendor, AccountService accountService, RetryService retries) {
        this.vendor = vendor;
        this.accountService = accountService;
        this.retries = retries;
    }

    @Override
    public PaymentType type() {
        return PaymentType.WITHDRAWAL;
    }

    @Override
    public PaymentStatus status() {
        return PaymentStatus.INITIATED;
    }

    @Override
    public StepResult handle(Payment p) {
        // money may already be moving: never give up on Retryable here
        return switch (vendor.confirm(p.getVendorPaymentId())) {
            case VendorResult.Success<VendorPayment> s -> {
                accountService.settle(p.getId());                                         // tx: SETTLE + COMPLETED
                yield StepResult.DONE;
            }
            case VendorResult.Rejected<VendorPayment> r -> {
                accountService.release(p.getId());                                        // tx: RELEASE + DECLINED
                yield StepResult.DONE;
            }
            case VendorResult.Retryable<VendorPayment> r -> {
                retries.scheduleRetry(p.getId(), r.reason());                   // no attempt limit here
                yield StepResult.DONE;
            }
            case VendorResult.Throttled<VendorPayment> t -> {
                retries.deferRetry(p.getId(), t.retryAfter(), t.reason());
                yield new StepResult.Throttled(t.retryAfter());
            }
        };
    }
}
