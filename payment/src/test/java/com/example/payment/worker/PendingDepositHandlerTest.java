package com.example.payment.worker;

import com.example.payment.domain.Account;
import com.example.payment.domain.LedgerEntry;
import com.example.payment.domain.LedgerEntryType;
import com.example.payment.domain.Payment;
import com.example.payment.domain.PaymentStatus;
import com.example.payment.repository.AccountRepository;
import com.example.payment.repository.LedgerEntryRepository;
import com.example.payment.repository.PaymentRepository;
import com.example.payment.vendor.FakeVendorGateway;
import com.example.payment.vendor.VendorResult;
import com.example.vendor.api.VendorPayment;
import com.example.vendor.api.VendorPaymentStatus;
import com.example.vendor.api.VendorPaymentType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.example.payment.domain.LedgerEntryType.DEPOSIT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives the handler directly: each call is one attempt, without waiting for nextAttemptAt.
 * Rolled back after each test, on a fresh account of its own.
 */
@SpringBootTest
@Transactional
@Import(FakeVendorGateway.Config.class)
class PendingDepositHandlerTest {

    @Autowired PendingDepositHandler handler;
    @Autowired FakeVendorGateway vendor;
    @Autowired AccountRepository accountRepository;
    @Autowired PaymentRepository payments;
    @Autowired LedgerEntryRepository ledger;

    Account account;
    String vendorId;
    Payment deposit;

    @BeforeEach
    void pendingDeposit() {
        vendor.reset();
        account = accountRepository.save(Account.open("test-" + UUID.randomUUID(), "USD"));
        vendorId = "payin-" + UUID.randomUUID();
        deposit = payments.save(Payment.newPendingDeposit(account, vendorId));
    }

    @Test
    void completedPayinIsCredited() {
        vendor.givenPayin(vendorId, 1000, "USD");

        assertThat(handler.handle(deposit)).isEqualTo(StepResult.DONE);

        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(deposit.getAmount()).isEqualTo(1000);
        assertThat(deposit.getCurrency()).isEqualTo("USD");
        assertThat(balance()).isEqualTo(1000);
        assertThat(entries()).containsExactly(DEPOSIT);
        assertThat(vendor.getCalls()).containsExactly(vendorId);
    }

    @Test
    void aSecondStepOnTheSameSnapshotDoesNotCreditTwice() {
        vendor.givenPayin(vendorId, 1000, "USD");

        handler.handle(deposit);
        handler.handle(deposit);

        assertThat(balance()).isEqualTo(1000);
        assertThat(entries()).containsExactly(DEPOSIT);
    }

    @Test
    void payinNotCompletedYetIsRetriedThenCredited() {
        vendor.given(payin(VendorPaymentType.PAYIN, VendorPaymentStatus.CREATED, 1000, "USD"));

        handler.handle(deposit);

        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(deposit.getAttempts()).isEqualTo(1);
        assertThat(deposit.getNextAttemptAt()).isAfter(Instant.now());
        assertThat(balance()).isZero();

        vendor.givenPayin(vendorId, 1000, "USD");                    // the vendor completes it
        handler.handle(deposit);

        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(balance()).isEqualTo(1000);
    }

    @Test
    void vendorDownIsRetriedWithoutLimitThenCredited() {
        vendor.givenPayin(vendorId, 1000, "USD");
        for (int i = 1; i <= 8; i++) {
            vendor.onGet(new VendorResult.Retryable<>("503 Service Unavailable"));
            handler.handle(deposit);
            assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.PENDING);
            assertThat(deposit.getAttempts()).isEqualTo(i);
        }
        assertThat(deposit.getLastError()).isEqualTo("503 Service Unavailable");

        handler.handle(deposit);                                      // vendor is back

        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(balance()).isEqualTo(1000);
    }

    @Test
    void throttledIsDeferredWithoutCountingAnAttempt() {
        vendor.onGet(new VendorResult.Throttled<>(Duration.ofSeconds(30), "429 Too Many Requests"));

        StepResult result = handler.handle(deposit);

        assertThat(result).isEqualTo(new StepResult.Throttled(Duration.ofSeconds(30)));
        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(deposit.getAttempts()).isZero();
        assertThat(deposit.getNextAttemptAt()).isAfter(Instant.now().plusSeconds(29));
    }

    @Test
    void payoutIsDeclined() {
        vendor.given(payin(VendorPaymentType.PAYOUT, VendorPaymentStatus.COMPLETED, 1000, "USD"));
        assertDeclined("not a payin");
    }

    @Test
    void payoutNotCompletedYetIsDeclinedNotRetried() {
        vendor.given(payin(VendorPaymentType.PAYOUT, VendorPaymentStatus.CREATED, 1000, "USD"));
        assertDeclined("not a payin");
    }

    @Test
    void rejectedPayinIsDeclined() {
        vendor.given(payin(VendorPaymentType.PAYIN, VendorPaymentStatus.REJECTED, 1000, "USD"));
        assertDeclined("REJECTED");
    }

    @Test
    void payinInOtherCurrencyIsDeclined() {
        vendor.givenPayin(vendorId, 1000, "EUR");
        assertDeclined("account is in USD");
    }

    @Test
    void unknownVendorPaymentIsDeclined() {
        assertDeclined("not found");                                 // the fake answers Rejected(404)
    }

    private void assertDeclined(String reasonPart) {
        handler.handle(deposit);

        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.DECLINED);
        assertThat(deposit.getLastError()).contains(reasonPart);
        assertThat(deposit.getAmount()).isNull();
        assertThat(balance()).isZero();
        assertThat(entries()).isEmpty();
    }

    private VendorPayment payin(VendorPaymentType type, VendorPaymentStatus status, long amount, String currency) {
        return new VendorPayment(vendorId, null, type, status, amount, currency);
    }

    private long balance() {
        return accountRepository.findById(account.getId()).orElseThrow().getBalance();
    }

    private List<LedgerEntryType> entries() {
        return ledger.findByPaymentId(deposit.getId()).stream().map(LedgerEntry::getEntryType).toList();
    }
}
