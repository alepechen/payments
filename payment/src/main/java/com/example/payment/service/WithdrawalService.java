package com.example.payment.service;

import com.example.payment.domain.Account;
import com.example.payment.domain.Payment;
import com.example.payment.domain.PaymentType;
import com.example.payment.domain.PaymentStatus;
import com.example.payment.dto.CreateResult;
import com.example.payment.dto.CreateWithdrawalRequest;
import com.example.payment.exception.CurrencyMismatchException;
import com.example.payment.exception.IdempotencyConflictException;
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

@Service
public class WithdrawalService {

    private static final Logger log = LoggerFactory.getLogger(WithdrawalService.class);

    private final PaymentRepository payments;
    private final AccountQueryService accounts;
    private final AccountRepository accountRepository;
    private final TransactionTemplate newTx;

    public WithdrawalService(PaymentRepository payments, AccountQueryService accounts,
                             AccountRepository accountRepository, PlatformTransactionManager txManager) {
        this.payments = payments;
        this.accounts = accounts;
        this.accountRepository = accountRepository;
        this.newTx = new TransactionTemplate(txManager);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Deliberately not {@code @Transactional}: the insert and the re-read each need their own transaction. */
    public CreateResult create(CreateWithdrawalRequest request) {
        String key = request.idempotencyKey();

        // 1. Fast path: replay of an earlier request
        Optional<Payment> existing = payments.findByClientIdempotencyKey(key);
        if (existing.isPresent()) {
            return replay(existing.get(), request);
        }
        Account account = accounts.current();
        if (!account.getCurrency().equals(request.currency())) {
            throw new CurrencyMismatchException(account.getCurrency(), request.currency());
        }

        try {
            // 2. Insert in its own transaction; saveAndFlush makes the unique constraint fire here
            Payment created = newTx.execute(tx -> payments.saveAndFlush(Payment.newWithdrawal(
                    accountRepository.getReferenceById(account.getId()),
                    request.amount(), request.currency(), key)));
            return new CreateResult(created, true);
        } catch (DataIntegrityViolationException e) {
            // 3. Lost the race on uq_client_idempotency_key: the insert's transaction has rolled back, so this read is a
            //    fresh one. No row with our key means it was some other violation (FK, NOT NULL, CHECK):
            //    orElseThrow rethrows it instead of disguising it as a replay.
            Payment winner = payments.findByClientIdempotencyKey(key).orElseThrow(() -> e);
            return replay(winner, request);
        }
    }

    @Transactional(readOnly = true)
    public Payment get(UUID id) {
        return payments.findById(id)
                .filter(p -> p.getType() == PaymentType.WITHDRAWAL)
                .orElseThrow(() -> new NotFoundException("Withdrawal %s not found".formatted(id)));
    }

    private CreateResult replay(Payment existing, CreateWithdrawalRequest request) {
        boolean sameRequest = existing.getType() == PaymentType.WITHDRAWAL
                && existing.getAmount() == request.amount()          // a withdrawal's amount is never null
                && existing.getCurrency().equals(request.currency());
        if (!sameRequest) {
            throw new IdempotencyConflictException(
                    "Idempotency key %s was already used with a different request".formatted(request.idempotencyKey()));
        }
        return new CreateResult(existing, false);
    }

    // --- worker outcomes: one short transaction each, no money moves here (see AccountService) ---

    @Transactional
    public void decline(UUID id, String reason) {
        PaymentGuard.reloadIfStatusIs(payments, id, PaymentStatus.CREATED).ifPresent(p -> p.decline(reason));
    }

    @Transactional
    public void markInitiated(UUID id, String vendorPaymentId) {
        PaymentGuard.reloadIfStatusIs(payments, id, PaymentStatus.HELD).ifPresent(p -> p.markInitiated(vendorPaymentId));
    }
}
