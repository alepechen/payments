package com.example.payment.repository;

import com.example.payment.domain.Account;
import com.example.payment.domain.Payment;
import com.example.payment.domain.PaymentStatus;
import com.example.payment.domain.PaymentType;
import com.example.payment.service.AccountQueryService;
import com.example.payment.vendor.FakeVendorGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Not @Transactional: each save commits, so constraints fire for real. Unique vendor ids instead of cleanup. */
@SpringBootTest
@Import(FakeVendorGateway.Config.class)
class PaymentPersistenceTest {

    @Autowired PaymentRepository payments;
    @Autowired AccountQueryService accounts;
    @Autowired PlatformTransactionManager txManager;

    Account account;
    String vendorId;

    @BeforeEach
    void setUp() {
        account = accounts.current();
        vendorId = "payin-" + UUID.randomUUID();
    }

    @Test
    void pendingDepositIsStoredWithoutAmountAndCompletesLater() {
        UUID id = payments.saveAndFlush(Payment.newPendingDeposit(account, vendorId)).getId();

        Payment pending = payments.findById(id).orElseThrow();
        assertThat(pending.getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(pending.getAmount()).isNull();
        assertThat(pending.getCurrency()).isNull();

        new TransactionTemplate(txManager).executeWithoutResult(
                s -> payments.findById(id).orElseThrow().completeDeposit(1000, "USD"));

        Payment completed = payments.findById(id).orElseThrow();
        assertThat(completed.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(completed.getAmount()).isEqualTo(1000);
        assertThat(completed.getCurrency()).isEqualTo("USD");
    }

    @Test
    void pendingDepositIsDueForTheWorker() {
        UUID id = payments.saveAndFlush(Payment.newPendingDeposit(account, vendorId)).getId();

        List<Payment> due = payments.findTop10ByTypeAndStatusInAndNextAttemptAtBeforeOrderByNextAttemptAt(
                PaymentType.DEPOSIT, List.of(PaymentStatus.PENDING), Instant.now().plusSeconds(1));

        assertThat(due).extracting(Payment::getId).contains(id);
    }

    @Test
    void oneDepositPerVendorPaymentWhateverItsStatus() {
        payments.saveAndFlush(Payment.newPendingDeposit(account, vendorId));

        assertThatThrownBy(() -> payments.saveAndFlush(Payment.newDeposit(account, 1000, "USD", vendorId)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> payments.saveAndFlush(Payment.newPendingDeposit(account, vendorId)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void databaseRejectsANonPendingPaymentWithoutPositiveAmountAndCurrency() {
        assertThatThrownBy(() -> payments.saveAndFlush(Payment.newDeposit(account, 0, "USD", vendorId)))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> payments.saveAndFlush(
                Payment.newWithdrawal(account, 100, null, "key-" + UUID.randomUUID())))
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
