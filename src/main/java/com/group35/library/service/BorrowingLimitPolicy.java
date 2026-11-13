package com.group35.library.service;

import com.group35.library.domain.Member;

/** BR-03: how many ACTIVE loans a member may hold at the same time. */
public interface BorrowingLimitPolicy {
    int maxActiveLoans(Member member);
}
