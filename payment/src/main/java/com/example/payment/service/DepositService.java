package com.example.payment.service;

import com.example.payment.domain.Account;
import com.example.payment.domain.Payment;
import com.example.payment.domain.PaymentStatus;
import com.example.payment.domain.PaymentType;
import com.example.payment.dto.CreateResult;
import com.example.payment.exception.InvalidDepositException;
import com.example.payment.exception.NotFoundException;
import com.example.payment.repository.AccountRepository;
import com.example.payment.repository.PaymentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;

/**
 * Deposits: the webhook and {@code POST /deposits} only record that a deposit exists ({@link #registerPending});
 * the worker reads the vendor and finishes it ({@link #complete} or {@link #decline}).
 */
@Service
public class DepositService {

    private static final Logger log = LoggerFactory.getLogger(DepositService.class);

    private final PaymentRepository payments;
    private final AccountQueryService accounts;
    private final AccountRepository accountRepository;
    private final AccountService accountService;
    private final TransactionTemplate newTx;

    public DepositService(PaymentRepository payments, AccountQueryService accounts,
                          AccountRepository accountRepository, AccountService accountService,
                          PlatformTransactionManager txManager) {
        this.payments = payments;
        this.accounts = accounts;
        this.accountRepository = accountRepository;
        this.accountService = accountService;
        this.newTx = new TransactionTemplate(txManager);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Records a PENDING deposit with no amount; never calls the vendor and never moves money. Idempotent by
     * {@code uq_vendor_payment_id}: a repeat returns the existing deposit, in whatever status, with
     * {@code created = false}. Deliberately not {@code @Transactional}: the insert and the re-read after a lost
     * race each need their own transaction.
     *
     * @throws InvalidDepositException if the vendor payment id already belongs to a withdrawal
     */
    public CreateResult registerPending(String vendorPaymentId) {
        Optional<Payment> existing = payments.findByVendorPaymentId(vendorPaymentId);
        if (existing.isPresent()) {
            return replay(existing.get());
        }
        Account account = accounts.current();
        try {
            Payment pending = newTx.execute(tx -> payments.saveAndFlush(Payment.newPendingDeposit(
                    accountRepository.getReferenceById(account.getId()), vendorPaymentId)));
            log.info("payment={} deposit PENDING for vendor payment {}", pending.getId(), vendorPaymentId);
            return new CreateResult(pending, true);
        } catch (DataIntegrityViolationException e) {
            // Lost the race on uq_vendor_payment_id; no row with our key means some other violation: rethrow
            Payment winner = payments.findByVendorPaymentId(vendorPaymentId).orElseThrow(() -> e);
            return replay(winner);
        }
    }

    @Transactional(readOnly = true)
    public Payment get(UUID id) {
        return payments.findById(id)
                .filter(p -> p.getType() == PaymentType.DEPOSIT)
                .orElseThrow(() -> new NotFoundException("Deposit %s not found".formatted(id)));
    }

    /** For a client that learned of the deposit from the vendor, e.g. after a webhook: it has no deposit id. */
    @Transactional(readOnly = true)
    public Payment getByVendorPaymentId(String vendorPaymentId) {
        return payments.findByVendorPaymentId(vendorPaymentId)
                .filter(p -> p.getType() == PaymentType.DEPOSIT)
                .orElseThrow(() -> new NotFoundException("Deposit for vendor payment %s not found".formatted(vendorPaymentId)));
    }

    // --- worker outcomes: one short transaction each, a no-op if the deposit is no longer PENDING ---

    /** PENDING -> COMPLETED with the vendor's amount and currency, and the DEPOSIT ledger entry. */
    @Transactional
    public void complete(UUID id, long amount, String currency) {
        PaymentGuard.reloadIfStatusIs(payments, id, PaymentStatus.PENDING).ifPresent(p -> {
            p.completeDeposit(amount, currency);
            accountService.deposit(id);                                              // joins this transaction
            log.info("payment={} PENDING -> COMPLETED, deposit {} {}", id, amount, currency);
        });
    }

    /** PENDING -> DECLINED; nothing is credited. */
    @Transactional
    public void decline(UUID id, String reason) {
        PaymentGuard.reloadIfStatusIs(payments, id, PaymentStatus.PENDING).ifPresent(p -> {
            p.decline(reason);
            log.info("payment={} PENDING -> DECLINED: {}", id, reason);
        });
    }

    private static CreateResult replay(Payment existing) {
        if (existing.getType() != PaymentType.DEPOSIT) {
            throw new InvalidDepositException("Vendor payment %s belongs to a withdrawal".formatted(existing.getVendorPaymentId()));
        }
        return new CreateResult(existing, false);
    }
}
