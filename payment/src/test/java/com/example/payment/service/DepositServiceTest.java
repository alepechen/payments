package com.example.payment.service;

import com.example.payment.domain.LedgerEntry;
import com.example.payment.domain.LedgerEntryType;
import com.example.payment.domain.Payment;
import com.example.payment.domain.PaymentStatus;
import com.example.payment.domain.PaymentType;
import com.example.payment.dto.CreateResult;
import com.example.payment.dto.CreateWithdrawalRequest;
import com.example.payment.exception.InvalidDepositException;
import com.example.payment.exception.NotFoundException;
import com.example.payment.repository.LedgerEntryRepository;
import com.example.payment.repository.PaymentRepository;
import com.example.payment.vendor.FakeVendorGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Registration and the two worker outcomes. The vendor-reading step is tested in PendingDepositHandlerTest.
 * Not @Transactional: the concurrent test needs real, separate transactions. Uses unique vendor ids
 * instead of cleanup, and compares balances before/after because other tests share the account.
 */
@SpringBootTest
@Import(FakeVendorGateway.Config.class)
class DepositServiceTest {

    @Autowired DepositService deposits;
    @Autowired WithdrawalService withdrawals;
    @Autowired FakeVendorGateway vendor;
    @Autowired AccountQueryService accounts;
    @Autowired PaymentRepository payments;
    @Autowired LedgerEntryRepository ledger;
    @Autowired TransactionTemplate tx;

    String vendorId;

    @BeforeEach
    void setUp() {
        vendor.reset();
        vendorId = "payin-" + UUID.randomUUID();
    }

    @Test
    void registerPendingRecordsADepositWithoutCallingTheVendorOrMovingMoney() {
        long before = balance();

        CreateResult result = deposits.registerPending(vendorId);

        assertThat(result.created()).isTrue();
        assertThat(result.payment().getType()).isEqualTo(PaymentType.DEPOSIT);
        assertThat(result.payment().getStatus()).isEqualTo(PaymentStatus.PENDING);
        assertThat(result.payment().getAmount()).isNull();
        assertThat(balance()).isEqualTo(before);
        assertThat(entriesFor(vendorId)).isEmpty();
        assertThat(vendor.getCalls()).isEmpty();
    }

    @Test
    void registerPendingTwiceReturnsTheSameDeposit() {
        CreateResult first = deposits.registerPending(vendorId);
        CreateResult second = deposits.registerPending(vendorId);

        assertThat(second.created()).isFalse();
        assertThat(second.payment().getId()).isEqualTo(first.payment().getId());
    }

    @Test
    void registerPendingReturnsAFinishedDepositAsIs() {
        UUID id = deposits.registerPending(vendorId).payment().getId();
        deposits.complete(id, 1000, "USD");

        CreateResult again = deposits.registerPending(vendorId);

        assertThat(again.created()).isFalse();
        assertThat(again.payment().getStatus()).isEqualTo(PaymentStatus.COMPLETED);
    }

    @Test
    void concurrentRegistrationsInsertOnePendingDeposit() throws Exception {
        long before = balance();
        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<CreateResult>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return deposits.registerPending(vendorId);
                }));
            }
            ready.await();
            go.countDown();

            List<CreateResult> results = new ArrayList<>();
            for (Future<CreateResult> f : futures) {
                results.add(f.get());
            }

            assertThat(results).extracting(r -> r.payment().getId()).containsOnly(results.get(0).payment().getId());
            assertThat(results).filteredOn(CreateResult::created).hasSize(1);
            assertThat(results.get(0).payment().getStatus()).isEqualTo(PaymentStatus.PENDING);
            assertThat(balance()).isEqualTo(before);
            assertThat(entriesFor(vendorId)).isEmpty();
            assertThat(vendor.getCalls()).isEmpty();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aWithdrawalsVendorIdIsNotADeposit() {
        // give a withdrawal a vendor payment id, as the worker does after createPayout
        UUID withdrawal = withdrawals.create(
                new CreateWithdrawalRequest("key-" + UUID.randomUUID(), 1, "USD")).payment().getId();
        tx.executeWithoutResult(s -> {
            Payment p = payments.findById(withdrawal).orElseThrow();
            p.transitionTo(PaymentStatus.HELD);
            p.markInitiated(vendorId);
            p.transitionTo(PaymentStatus.DECLINED);            // terminal, so no worker test picks it up
        });

        assertThatThrownBy(() -> deposits.registerPending(vendorId))
                .isInstanceOf(InvalidDepositException.class)
                .hasMessageContaining("belongs to a withdrawal");
        assertThatThrownBy(() -> deposits.getByVendorPaymentId(vendorId)).isInstanceOf(NotFoundException.class);
    }

    @Test
    void completeCreditsOnceEvenIfCalledTwice() {
        UUID id = deposits.registerPending(vendorId).payment().getId();
        long before = balance();

        deposits.complete(id, 1000, "USD");
        deposits.complete(id, 1000, "USD");                    // a stale second worker step: no-op

        Payment deposit = payments.findById(id).orElseThrow();
        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.COMPLETED);
        assertThat(deposit.getAmount()).isEqualTo(1000);
        assertThat(deposit.getCurrency()).isEqualTo("USD");
        assertThat(balance()).isEqualTo(before + 1000);
        assertThat(entriesFor(vendorId)).containsExactly(LedgerEntryType.DEPOSIT);
    }

    @Test
    void declineCreditsNothingAndIsFinal() {
        UUID id = deposits.registerPending(vendorId).payment().getId();
        long before = balance();

        deposits.decline(id, "not a payin");
        deposits.complete(id, 1000, "USD");                    // too late: no longer PENDING

        Payment deposit = payments.findById(id).orElseThrow();
        assertThat(deposit.getStatus()).isEqualTo(PaymentStatus.DECLINED);
        assertThat(deposit.getLastError()).isEqualTo("not a payin");
        assertThat(deposit.getAmount()).isNull();
        assertThat(balance()).isEqualTo(before);
        assertThat(entriesFor(vendorId)).isEmpty();
    }

    @Test
    void getFindsDepositsOnly() {
        UUID id = deposits.registerPending(vendorId).payment().getId();
        assertThat(deposits.get(id).getId()).isEqualTo(id);
        assertThat(deposits.getByVendorPaymentId(vendorId).getId()).isEqualTo(id);

        UUID withdrawal = withdrawals.create(
                new CreateWithdrawalRequest("key-" + UUID.randomUUID(), 1, "USD")).payment().getId();
        assertThatThrownBy(() -> deposits.get(withdrawal)).isInstanceOf(NotFoundException.class);
        assertThatThrownBy(() -> deposits.get(UUID.randomUUID())).isInstanceOf(NotFoundException.class);
    }

    private long balance() {
        return accounts.current().getBalance();
    }

    private List<LedgerEntryType> entriesFor(String vendorPaymentId) {
        UUID paymentId = payments.findByVendorPaymentId(vendorPaymentId).orElseThrow().getId();
        return ledger.findByPaymentId(paymentId).stream()
                .map(LedgerEntry::getEntryType)
                .toList();
    }
}
