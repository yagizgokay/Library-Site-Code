package com.group35.library.domain;

/** BR-09 / SRS SR-11: why a copy left circulation. Stored as text in {@code copies.withdrawal_reason}. */
public enum WithdrawalReason {
    LOST,
    DAMAGED,
    OUTDATED,
    OTHER
}
