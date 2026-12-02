package com.example.payment.domain;

import com.example.payment.exception.IllegalStateTransitionException;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static com.example.payment.domain.PaymentStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PaymentStatusTest {

    /** Written out independently of the implementation on purpose. */
    private static final Map<PaymentStatus, Set<PaymentStatus>> ALLOWED = Map.of(
            PENDING, Set.of(COMPLETED, DECLINED),
            CREATED, Set.of(HELD, DECLINED),
            HELD, Set.of(INITIATED, DECLINED),
            INITIATED, Set.of(COMPLETED, DECLINED),
            COMPLETED, Set.of(),
            DECLINED, Set.of());

    @Test
    void everyTransitionIsAllowedOrForbiddenAsExpected() {
        for (PaymentStatus from : values()) {
            for (PaymentStatus to : values()) {
                assertThat(from.canMoveTo(to))
                        .as("%s -> %s", from, to)
                        .isEqualTo(ALLOWED.get(from).contains(to));
            }
        }
    }

    @Test
    void onlyCompletedAndDeclinedAreTerminal() {
        for (PaymentStatus status : values()) {
            assertThat(status.isTerminal())
                    .as(status.name())
                    .isEqualTo(status == COMPLETED || status == DECLINED);
        }
    }

    @Test
    void nothingMovesIntoAStartStatus() {
        // this is what keeps deposits and withdrawals on their own paths
        for (PaymentStatus from : values()) {
            assertThat(from.canMoveTo(PENDING)).as("%s -> PENDING", from).isFalse();
            assertThat(from.canMoveTo(CREATED)).as("%s -> CREATED", from).isFalse();
        }
    }

    @Test
    void paymentRejectsForbiddenTransitionsAndKeepsItsStatus() {
        for (PaymentStatus from : values()) {
            for (PaymentStatus to : values()) {
                if (ALLOWED.get(from).contains(to)) {
                    continue;
                }
                Payment payment = paymentIn(from);
                assertThatThrownBy(() -> payment.transitionTo(to))
                        .as("%s -> %s", from, to)
                        .isInstanceOf(IllegalStateTransitionException.class);
                assertThat(payment.getStatus()).isEqualTo(from);
            }
        }
    }

    @Test
    void paymentAcceptsAllowedTransitions() {
        for (PaymentStatus from : values()) {
            for (PaymentStatus to : ALLOWED.get(from)) {
                Payment payment = paymentIn(from);
                payment.transitionTo(to);
                assertThat(payment.getStatus()).isEqualTo(to);
            }
        }
    }

    /** Walks the happy path to reach the requested status, since status has no setter. */
    private static Payment paymentIn(PaymentStatus target) {
        if (target == PENDING) {
            return Payment.newPendingDeposit(Account.open("test", "USD"), "pay_1");
        }
        Payment payment = Payment.newWithdrawal(Account.open("test", "USD"), 100, "USD", "key-12345678");
        switch (target) {
            case PENDING, CREATED -> { }
            case HELD -> payment.transitionTo(HELD);
            case INITIATED -> { payment.transitionTo(HELD); payment.transitionTo(INITIATED); }
            case COMPLETED -> { payment.transitionTo(HELD); payment.transitionTo(INITIATED); payment.transitionTo(COMPLETED); }
            case DECLINED -> payment.transitionTo(DECLINED);
        }
        return payment;
    }
}
