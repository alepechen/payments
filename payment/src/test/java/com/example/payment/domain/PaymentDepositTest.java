package com.example.payment.domain;

import com.example.payment.exception.IllegalStateTransitionException;
import org.junit.jupiter.api.Test;

import static com.example.payment.domain.PaymentStatus.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Deposit-specific behaviour of {@link Payment}. The transition table itself is in {@link PaymentStatusTest}. */
class PaymentDepositTest {

    private final Account account = Account.open("test", "USD");

    @Test
    void pendingDepositHasNoAmountUntilCompleted() {
        Payment deposit = Payment.newPendingDeposit(account, "pay_1");
        assertThat(deposit.getType()).isEqualTo(PaymentType.DEPOSIT);
        assertThat(deposit.getStatus()).isEqualTo(PENDING);
        assertThat(deposit.getAmount()).isNull();
        assertThat(deposit.getCurrency()).isNull();
        assertThat(deposit.getVendorPaymentId()).isEqualTo("pay_1");

        deposit.completeDeposit(1000, "USD");

        assertThat(deposit.getStatus()).isEqualTo(COMPLETED);
        assertThat(deposit.getAmount()).isEqualTo(1000);
        assertThat(deposit.getCurrency()).isEqualTo("USD");
    }

    @Test
    void completeDepositRejectsNonPositiveAmountAndKeepsPending() {
        Payment deposit = Payment.newPendingDeposit(account, "pay_1");
        assertThatThrownBy(() -> deposit.completeDeposit(0, "USD")).isInstanceOf(IllegalArgumentException.class);
        assertThat(deposit.getStatus()).isEqualTo(PENDING);
        assertThat(deposit.getAmount()).isNull();
    }

    @Test
    void completedDepositCannotCompleteAgain() {
        Payment deposit = Payment.newPendingDeposit(account, "pay_1");
        deposit.completeDeposit(1000, "USD");
        assertThatThrownBy(() -> deposit.completeDeposit(5000, "USD")).isInstanceOf(IllegalStateTransitionException.class);
        assertThat(deposit.getAmount()).isEqualTo(1000);
    }

    @Test
    void pendingDepositCanBeDeclined() {
        Payment deposit = Payment.newPendingDeposit(account, "pay_1");
        deposit.decline("not a payin");
        assertThat(deposit.getStatus()).isEqualTo(DECLINED);
        assertThat(deposit.getLastError()).isEqualTo("not a payin");
    }

    @Test
    void pendingDepositCannotTakeTheWithdrawalPath() {
        Payment deposit = Payment.newPendingDeposit(account, "pay_1");
        assertThatThrownBy(() -> deposit.transitionTo(HELD)).isInstanceOf(IllegalStateTransitionException.class);
        assertThat(deposit.getStatus()).isEqualTo(PENDING);
    }

    @Test
    void completeDepositRefusesAnInitiatedWithdrawal() {
        // INITIATED -> COMPLETED is a valid move, so only the type check stops this
        Payment withdrawal = Payment.newWithdrawal(account, 100, "USD", "key-12345678");
        withdrawal.transitionTo(HELD);
        withdrawal.transitionTo(INITIATED);

        assertThatThrownBy(() -> withdrawal.completeDeposit(999, "USD"))
                .isInstanceOf(IllegalStateTransitionException.class);
        assertThat(withdrawal.getStatus()).isEqualTo(INITIATED);
        assertThat(withdrawal.getAmount()).isEqualTo(100);
    }
}
