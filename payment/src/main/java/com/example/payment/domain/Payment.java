package com.example.payment.domain;

import com.example.payment.exception.IllegalStateTransitionException;
import jakarta.persistence.*;
import org.hibernate.annotations.Check;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(uniqueConstraints = {
        @UniqueConstraint(name = "uq_client_idempotency_key", columnNames = "client_idempotency_key"),
        @UniqueConstraint(name = "uq_vendor_payment_id",      columnNames = "vendor_payment_id")
}, indexes = @Index(name = "ix_payment_status_due", columnList = "status, next_attempt_at"))
// Amount and currency may only be missing on a deposit whose vendor payment we haven't read (PENDING),
// or couldn't use (DECLINED). Everything else must have a positive amount and a currency.
@Check(constraints = "(amount IS NOT NULL AND currency IS NOT NULL AND amount > 0)"
        + " OR (type = 'DEPOSIT' AND status IN ('PENDING', 'DECLINED'))")
public class Payment {
    @Id
    UUID id;                                   // generated in code: UUID.randomUUID()
    @ManyToOne(optional = false) Account account;
    @Enumerated(EnumType.STRING) @Column(nullable = false) PaymentType type;
    @Enumerated(EnumType.STRING) @Column(nullable = false) PaymentStatus status;
    Long amount;                               // null while a deposit is PENDING
    @Column(length = 3) String currency;       // null while a deposit is PENDING
    @Column(name = "client_idempotency_key") String clientIdempotencyKey;
    @Column(name = "vendor_payment_id") String vendorPaymentId;
    int attempts;
    @Column(name = "next_attempt_at", nullable = false)
    Instant nextAttemptAt;
    String lastError;
    @Column(nullable = false) Instant createdAt;
    Instant updatedAt;
    // Wrapper type on purpose: the id is assigned in code, so a null version is how Spring Data
    // knows the entity is new (persist() instead of merge() with a SELECT first).
    @Version Long version;

    public static Payment newWithdrawal(Account account, long amount, String currency, String idempotencyKey) {
        Instant now = Instant.now();
        Payment p = new Payment();
        p.id = UUID.randomUUID();
        p.account = account;
        p.type = PaymentType.WITHDRAWAL;
        p.status = PaymentStatus.CREATED;
        p.amount = amount;
        p.currency = currency;
        p.clientIdempotencyKey = idempotencyKey;
        p.nextAttemptAt = now;
        p.createdAt = now;
        p.updatedAt = now;
        return p;
    }

    /** A deposit already read from the vendor and credited in the same transaction ({@code DepositService}). */
    public static Payment newDeposit(Account account, long amount, String currency, String vendorPaymentId) {
        Payment p = deposit(account, vendorPaymentId, PaymentStatus.COMPLETED);
        p.amount = amount;
        p.currency = currency;
        return p;
    }

    /**
     * A deposit we were told about (webhook or {@code POST /deposits}) but haven't read from the vendor yet.
     * Amount and currency stay unknown until {@link #completeDeposit}; the worker picks it up right away.
     */
    public static Payment newPendingDeposit(Account account, String vendorPaymentId) {
        return deposit(account, vendorPaymentId, PaymentStatus.PENDING);
    }

    private static Payment deposit(Account account, String vendorPaymentId, PaymentStatus status) {
        Instant now = Instant.now();
        Payment p = new Payment();
        p.id = UUID.randomUUID();
        p.account = account;
        p.type = PaymentType.DEPOSIT;
        p.status = status;
        p.vendorPaymentId = vendorPaymentId;
        p.nextAttemptAt = now;
        p.createdAt = now;
        p.updatedAt = now;
        return p;
    }

    public void transitionTo(PaymentStatus next) {
        if (!status.canMoveTo(next)) {
            throw new IllegalStateTransitionException(id, status, next);
        }
        this.status = next;
        this.updatedAt = Instant.now();
        this.nextAttemptAt = this.updatedAt;   // every status change makes the next step due immediately
    }

    /**
     * PENDING -> COMPLETED: the vendor payment checked out, so the deposit learns its amount and currency.
     * Doesn't move money: call {@code AccountService.deposit} in the same transaction.
     */
    public void completeDeposit(long amount, String currency) {
        if (amount <= 0) {
            throw new IllegalArgumentException("Deposit amount must be positive: " + amount);
        }
        // INITIATED -> COMPLETED is also a valid move, so the type check is what keeps withdrawals out
        if (type != PaymentType.DEPOSIT) {
            throw new IllegalStateTransitionException(id, status, PaymentStatus.COMPLETED);
        }
        transitionTo(PaymentStatus.COMPLETED);   // throws unless PENDING
        this.amount = amount;
        this.currency = currency;
        this.attempts = 0;
        this.lastError = null;
    }

    /** CREATED -> HELD: funds reserved; the next step starts with a clean attempt count. */
    public void markHeld() {
        transitionTo(PaymentStatus.HELD);
        this.attempts = 0;
        this.lastError = null;
    }

    /** HELD -> INITIATED: the vendor accepted the payout. */
    public void markInitiated(String vendorPaymentId) {
        transitionTo(PaymentStatus.INITIATED);
        this.vendorPaymentId = vendorPaymentId;
        this.attempts = 0;
        this.lastError = null;
    }

    /**
     * Withdrawal CREATED -> DECLINED (no hold exists yet), or deposit PENDING -> DECLINED (nothing credited).
     * Never touches money.
     */
    public void decline(String reason) {
        transitionTo(PaymentStatus.DECLINED);
        this.lastError = reason;
    }

    /** A failed attempt: counts toward the limit and waits until {@code next}. */
    public void recordRetry(String error, Instant next) {
        this.attempts++;
        this.lastError = error;
        this.nextAttemptAt = next;
        this.updatedAt = Instant.now();
    }

    /** We didn't get to try (throttled): wait until {@code next}, no attempt counted. */
    public void deferUntil(Instant next, String reason) {
        this.lastError = reason;
        this.nextAttemptAt = next;
        this.updatedAt = Instant.now();
    }

    public int getAttempts() {
        return attempts;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public String getLastError() {
        return lastError;
    }

    public String getVendorPaymentId() {
        return vendorPaymentId;
    }

    public UUID getId() {
        return id;
    }

    public PaymentType getType() {
        return type;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public String getClientIdempotencyKey() {
        return clientIdempotencyKey;
    }

    public Account getAccount() {
        return account;
    }

    /** Null only for a deposit that is PENDING, or was DECLINED before its amount was known. */
    public Long getAmount() {
        return amount;
    }

    /** Null only for a deposit that is PENDING, or was DECLINED before its currency was known. */
    public String getCurrency() {
        return currency;
    }
}
