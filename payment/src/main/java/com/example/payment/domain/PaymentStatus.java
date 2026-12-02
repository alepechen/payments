package com.example.payment.domain;

import java.util.Map;
import java.util.Set;

/**
 * Status of a {@link Payment}, shared by both types. The two types never cross because of where they start
 * and because nothing moves into a start status:
 * <ul>
 *   <li>deposit: PENDING -> COMPLETED | DECLINED (or created COMPLETED directly)</li>
 *   <li>withdrawal: CREATED -> HELD -> INITIATED -> COMPLETED, or -> DECLINED from any of those</li>
 * </ul>
 */
public enum PaymentStatus {
    PENDING, CREATED, HELD, INITIATED, COMPLETED, DECLINED;

    private static final Map<PaymentStatus, Set<PaymentStatus>> ALLOWED = Map.of(
            PENDING,   Set.of(COMPLETED, DECLINED),     // deposits only
            CREATED,   Set.of(HELD, DECLINED),          // withdrawals only, from here down to INITIATED
            HELD,      Set.of(INITIATED, DECLINED),
            INITIATED, Set.of(COMPLETED, DECLINED),
            COMPLETED, Set.of(),
            DECLINED,  Set.of()
    );

    public boolean canMoveTo(PaymentStatus next) { return ALLOWED.get(this).contains(next); }
    public boolean isTerminal() { return ALLOWED.get(this).isEmpty(); }
}
